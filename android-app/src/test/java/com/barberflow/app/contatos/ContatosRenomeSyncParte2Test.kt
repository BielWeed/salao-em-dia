package com.barberflow.app.contatos

import android.provider.ContactsContract.CommonDataKinds.Phone
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.InboundEventEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Aprender o nome novo do contato ao abrir Clientes (parte 2). Mesmas garantias e elenco de [ContatosRenomeSyncTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
internal class ContatosRenomeSyncParte2Test : ContatosRenomeSyncTestBase() {
    // ------------------------------------------------------------------ o marcador por telefone: dúvida nunca renomeia (continuação)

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

    @Test
    fun `merging an earlier marker into a later contact marker reloads the target so clientId is preserved and counted once`() = runBlocking {
        // Sem recarregar o marcador de destino, a iteração do segundo marcador lia o snapshot antigo (clientId = null)
        // depois da fusão e sobrescrevia o clientId recém-herdado de volta para null, contando 2 atualizações.
        dao.saveClient(ClientEntity("c-ana", "Ana", "11999990001"))
        val idAntigo = preBlockId("k-ana-antiga")
        val idContato = preBlockId("k-ana-atual")
        assertTrue("a fusão precisa acontecer antes da iteração do marcador de destino", idAntigo < idContato)
        dao.saveMessagingBinding(marcador(idAntigo, "Ana", "c-ana"))
        dao.saveMessagingBinding(marcador(idContato, "Ana", null))
        dao.insertEvent(InboundEventEntity(variosEventKey(idAntigo), 100L))

        val leitura = lidos(contato("k-ana-atual", "Ana Paula", "11999990001"))
        val r = concluido(sincronizar(leitura))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(1, r.marcadoresAtualizados)
        assertNull(dao.messagingBinding(idAntigo))
        val sobrevivente = requireNotNull(dao.messagingBinding(idContato))
        assertEquals("Ana Paula", sobrevivente.displayLabel)
        assertEquals("c-ana", sobrevivente.clientId)
        assertTrue(sobrevivente.blocked)
        assertEquals(0, dao.inboundEventCount(variosEventKey(idAntigo)))
        assertEquals(1, dao.inboundEventCount(variosEventKey(idContato)))

        val segunda = concluido(sincronizar(leitura))
        assertEquals(0, segunda.clientesAtualizados)
        assertEquals(0, segunda.marcadoresAtualizados)
        assertEquals("c-ana", dao.messagingBinding(idContato)!!.clientId)
    }

    @Test
    fun `gravarMarcador never merges legacy marker into another client or different label marker`() = runBlocking {
        val ana = contato("k-ana", "Ana", "(34) 99111-0001")
        val idLegado = preBlockId("legado-1")
        val idDestino = preBlockId(ana.chave)
        dao.saveClient(ClientEntity("C1", "Ana", "(34) 99111-0001"))
        dao.saveClient(ClientEntity("C2", "Outro", "(34) 99222-0002"))
        dao.saveMessagingBinding(marcador(idLegado, "Ana", "C1"))
        dao.saveMessagingBinding(marcador(idDestino, "Outro", "C2"))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(idLegado), 100L))
        dao.insertEvent(InboundEventEntity(variosEventKey(idLegado), 110L))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(idDestino), 200L))

        val r1 = concluido(sincronizar(lidos(ana)))
        val r2 = concluido(sincronizar(lidos(ana)))

        assertEquals(0, r1.marcadoresAtualizados)
        assertEquals(0, r2.marcadoresAtualizados)
        val mC1 = requireNotNull(dao.messagingBinding(idLegado))
        assertEquals("C1", mC1.clientId)
        assertEquals("Ana", mC1.displayLabel)
        assertTrue(mC1.blocked)
        val mC2 = requireNotNull(dao.messagingBinding(idDestino))
        assertEquals("C2", mC2.clientId)
        assertEquals("Outro", mC2.displayLabel)
        assertTrue(mC2.blocked)
        assertEquals(100L, dao.inboundEventAt(marcadoEventKey(idLegado)))
        assertEquals(110L, dao.inboundEventAt(variosEventKey(idLegado)))
        assertEquals(200L, dao.inboundEventAt(marcadoEventKey(idDestino)))

        // Mesmo sem clientId no destino, rótulo diferente impede fusão.
        dao.saveMessagingBinding(marcador(idDestino, "Outro", null))
        val rSemCliente = concluido(sincronizar(lidos(ana)))
        assertEquals(0, rSemCliente.marcadoresAtualizados)
        assertNotNull(dao.messagingBinding(idLegado))
        assertEquals("Outro", dao.messagingBinding(idDestino)!!.displayLabel)
        assertNull(dao.messagingBinding(idDestino)!!.clientId)

        // Mesmo com rótulo igual, clientId conflitante impede fusão.
        dao.saveMessagingBinding(marcador(idDestino, "Ana", "C2"))
        val rClienteDiferente = concluido(sincronizar(lidos(ana)))
        assertEquals(0, rClienteDiferente.marcadoresAtualizados)
        assertNotNull(dao.messagingBinding(idLegado))
        assertEquals("C1", dao.messagingBinding(idLegado)!!.clientId)
        assertEquals("C2", dao.messagingBinding(idDestino)!!.clientId)
        assertEquals("Ana", dao.messagingBinding(idDestino)!!.displayLabel)
    }

    @Test
    fun `renaming two contacts with same unique phone to Carla updates only the first marker in Catalogo`() = runBlocking {
        // Sem atualizar conversasPorRotulo no Catalogo, M2 também viraria "Carla" com outro clientId.
        val (k1, k2) = listOf("k-carla-1", "k-carla-2").sortedBy(::preBlockId)
        val h1 = preBlockId(k1)
        val h2 = preBlockId(k2)
        assertTrue(h1 < h2)
        dao.saveClient(ClientEntity("cli-1", "Antigo 1", "11999990000", null))
        dao.saveClient(ClientEntity("cli-2", "Antigo 2", "11999990000", null))
        dao.saveMessagingBinding(marcador(h1, "Antigo 1", "cli-1"))
        dao.saveMessagingBinding(marcador(h2, "Antigo 2", "cli-2"))
        val leitura = lidos(
            contato(k1, "Carla", "11999990000"),
            contato(k2, "Carla", "11999990000"),
        )

        val r = concluido(sincronizar(leitura))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(1, r.marcadoresAtualizados)
        val m1 = requireNotNull(dao.messagingBinding(h1))
        val m2 = requireNotNull(dao.messagingBinding(h2))
        assertEquals("Carla", m1.displayLabel)
        assertEquals("cli-1", m1.clientId)
        assertTrue(m1.blocked)
        assertEquals("Antigo 2", m2.displayLabel)
        assertEquals("cli-2", m2.clientId)
        assertTrue(m2.blocked)

        val segunda = concluido(sincronizar(leitura))
        assertEquals(0, segunda.clientesAtualizados)
        assertEquals(0, segunda.marcadoresAtualizados)
        assertEquals("Carla", dao.messagingBinding(h1)!!.displayLabel)
        assertEquals("Antigo 2", dao.messagingBinding(h2)!!.displayLabel)
    }

    @Test
    fun `swapping Ana to Bia and Clara to Ana updates both markers in a single sync`() = runBlocking {
        // Sem remover H1 do rótulo "ana" no Catalogo após movê-lo para "bia", M2 ficaria preso em "Clara" até o próximo sync.
        val (k1, k2) = listOf("k-troca-1", "k-troca-2").sortedBy(::preBlockId)
        val h1 = preBlockId(k1)
        val h2 = preBlockId(k2)
        assertTrue(h1 < h2)
        dao.saveMessagingBinding(marcador(h1, "Ana"))
        dao.saveMessagingBinding(marcador(h2, "Clara"))
        val leitura = lidos(
            contato(k1, "Bia", "11999990001"),
            contato(k2, "Ana", "11999990002"),
        )

        val r = concluido(sincronizar(leitura))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(2, r.marcadoresAtualizados)
        val m1 = requireNotNull(dao.messagingBinding(h1))
        val m2 = requireNotNull(dao.messagingBinding(h2))
        assertEquals("Bia", m1.displayLabel)
        assertTrue(m1.blocked)
        assertEquals("Ana", m2.displayLabel)
        assertTrue(m2.blocked)

        val segunda = concluido(sincronizar(leitura))
        assertEquals(0, segunda.clientesAtualizados)
        assertEquals(0, segunda.marcadoresAtualizados)
        assertEquals("Bia", dao.messagingBinding(h1)!!.displayLabel)
        assertEquals("Ana", dao.messagingBinding(h2)!!.displayLabel)
    }

    @Test
    fun `merging a marker into an existing marker clears old entries and keeps inherited clientId in Catalogo`() = runBlocking {
        // Parte 1: fusão de M_old(idAntigo, "Ana", "cli-ana") em M_dest(idDestino, "Ana", null) renomeado para "Ana Paula":
        // remove idAntigo e o rótulo antigo de idDestino (liberando "Ana" para M_clara) e registra idDestino com "cli-ana"
        // em "ana paula" (impedindo M_dup de outro cliente de tomar "Ana Paula").
        val idAntigo = preBlockId("k-fusao-velho")
        val idDestino = preBlockId("k-fusao-ana")
        val idClara = preBlockId("k-fusao-clara")
        val idDup = preBlockId("k-fusao-dup")
        assertTrue(idAntigo < idDestino)
        assertTrue(idDestino < idClara)
        assertTrue(idClara < idDup)

        dao.saveClient(ClientEntity("cli-ana", "Cliente 1", "11999990001", encodeOrigem(OrigemCliente.Contatos(chaveHash = idDestino))))
        dao.saveClient(ClientEntity("cli-clara", "Cliente 2", "11999990002", null))
        dao.saveClient(ClientEntity("cli-dup", "Cliente 3", "11999990001", null))
        dao.saveMessagingBinding(marcador(idAntigo, "Ana", "cli-ana"))
        dao.saveMessagingBinding(marcador(idDestino, "Ana", null))
        dao.saveMessagingBinding(marcador(idClara, "Clara", "cli-clara"))
        dao.saveMessagingBinding(marcador(idDup, "Antigo Dup", "cli-dup"))
        val leitura = lidos(
            contato("k-fusao-ana", "Ana Paula", "11999990001"),
            contato("k-fusao-clara", "Ana", "11999990002"),
            contato("k-fusao-dup", "Ana Paula", "11999990001"),
        )

        val r = concluido(sincronizar(leitura))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(2, r.marcadoresAtualizados)
        assertNull(dao.messagingBinding(idAntigo))
        val sobrevivente = requireNotNull(dao.messagingBinding(idDestino))
        assertEquals("Ana Paula", sobrevivente.displayLabel)
        assertEquals("cli-ana", sobrevivente.clientId)
        assertTrue(sobrevivente.blocked)
        assertEquals("Ana", dao.messagingBinding(idClara)!!.displayLabel)
        assertEquals("cli-clara", dao.messagingBinding(idClara)!!.clientId)
        assertEquals("Antigo Dup", dao.messagingBinding(idDup)!!.displayLabel)
        assertEquals("cli-dup", dao.messagingBinding(idDup)!!.clientId)

        val segunda = concluido(sincronizar(leitura))
        assertEquals(0, segunda.clientesAtualizados)
        assertEquals(0, segunda.marcadoresAtualizados)

        // Parte 2: após fusão que herda "cli-bia", outro marcador do MESMO cliente pode adotar "Bia Silva"
        // (se Catalogo gravasse existente.clientId = null, bloquearia o próprio cliente).
        val idAntigo2 = preBlockId("k-fusao2-velho")
        val idDestino2 = preBlockId("k-fusao2-bia")
        val idMesmo = preBlockId("k-fusao2-mesmo")
        assertTrue(idAntigo2 < idDestino2)
        assertTrue(idDestino2 < idMesmo)

        dao.saveClient(ClientEntity("cli-bia", "Cliente Bia", "11999990003", encodeOrigem(OrigemCliente.Contatos(chaveHash = idDestino2))))
        dao.saveMessagingBinding(marcador(idAntigo2, "Bia", "cli-bia"))
        dao.saveMessagingBinding(marcador(idDestino2, "Bia", null))
        dao.saveMessagingBinding(marcador(idMesmo, "Antigo Bia", "cli-bia"))

        val r2 = concluido(
            sincronizar(
                lidos(
                    contato("k-fusao2-bia", "Bia Silva", "11999990003"),
                    contato("k-fusao2-mesmo", "Bia Silva", "11999990003"),
                ),
            ),
        )

        assertEquals(0, r2.clientesAtualizados)
        assertEquals(2, r2.marcadoresAtualizados)
        assertNull(dao.messagingBinding(idAntigo2))
        assertEquals("Bia Silva", dao.messagingBinding(idDestino2)!!.displayLabel)
        assertEquals("cli-bia", dao.messagingBinding(idDestino2)!!.clientId)
        assertEquals("Bia Silva", dao.messagingBinding(idMesmo)!!.displayLabel)
        assertEquals("cli-bia", dao.messagingBinding(idMesmo)!!.clientId)
    }

    @Test
    fun `updating only displayLabel when target id belongs to another marker updates Catalogo without moving id`() = runBlocking {
        // Branch de colisão sem fusão: gravarMarcador atualiza só displayLabel de M_old e não mexe em M_dest.
        // Catalogo deve mover idAntigo para "paula" (bloqueando M_dup e M_dest) sem apagar idDest de "outro" (bloqueando M_outro).
        val idAntigo = preBlockId("k-col-velho")
        val idDup = preBlockId("k-col-dup")
        val idOutro = preBlockId("k-col-outro")
        val idDest = preBlockId("k-col-dest")
        assertTrue(idAntigo < idDup)
        assertTrue(idDup < idOutro)
        assertTrue(idOutro < idDest)

        dao.saveClient(ClientEntity("cli-1", "Cliente 1", "11999990001", encodeOrigem(OrigemCliente.Contatos(chaveHash = idDest))))
        dao.saveClient(ClientEntity("cli-2", "Cliente 2", "11999990002", null))
        dao.saveClient(ClientEntity("cli-3", "Cliente 3", "11999990001", null))
        dao.saveClient(ClientEntity("cli-4", "Cliente 4", "11999990003", null))
        dao.saveMessagingBinding(marcador(idAntigo, "Antigo 1", "cli-1"))
        dao.saveMessagingBinding(marcador(idDest, "Outro", "cli-2"))
        dao.saveMessagingBinding(marcador(idDup, "Antigo 2", "cli-3"))
        dao.saveMessagingBinding(marcador(idOutro, "Antigo 3", "cli-4"))
        val leitura = lidos(
            contato("k-col-dest", "Paula", "11999990001"),
            contato("k-col-dup", "Paula", "11999990001"),
            contato("k-col-outro", "Outro", "11999990003"),
        )

        val r = concluido(sincronizar(leitura))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(1, r.marcadoresAtualizados)
        assertEquals("Paula", dao.messagingBinding(idAntigo)!!.displayLabel)
        assertEquals("cli-1", dao.messagingBinding(idAntigo)!!.clientId)
        assertEquals("Outro", dao.messagingBinding(idDest)!!.displayLabel)
        assertEquals("cli-2", dao.messagingBinding(idDest)!!.clientId)
        assertEquals("Antigo 2", dao.messagingBinding(idDup)!!.displayLabel)
        assertEquals("cli-3", dao.messagingBinding(idDup)!!.clientId)
        assertEquals("Antigo 3", dao.messagingBinding(idOutro)!!.displayLabel)
        assertEquals("cli-4", dao.messagingBinding(idOutro)!!.clientId)

        val segunda = concluido(sincronizar(leitura))
        assertEquals(0, segunda.clientesAtualizados)
        assertEquals(0, segunda.marcadoresAtualizados)
    }
}
