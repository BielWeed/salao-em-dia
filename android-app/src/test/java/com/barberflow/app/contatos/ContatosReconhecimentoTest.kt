package com.barberflow.app.contatos

import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.clientesconversas.ehProvisorioDoRobo
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Elenco inventado do desenho (mudancas.md): nada aqui é gente de verdade. */
class ContatosReconhecimentoTest {
    private fun numero(texto: String, tipo: Int = 2) = NumeroContato(texto, null, tipo, null)

    private fun contato(chave: String, nome: String, vararg numeros: String) =
        ContatoCelular(chave.hashCode().toLong(), chave, nome, numeros.map { numero(it) })

    private fun cliente(id: String, nome: String, telefone: String, source: String? = null, confirmado: Boolean = true) =
        ClientEntity(id, nome, telefone, source, confirmado)

    private fun conversa(id: String, rotulo: String, clientId: String? = null, visto: Long = 1_000, bloqueada: Boolean = false) =
        MessagingBindingEntity(
            conversationId = id,
            displayLabel = rotulo,
            clientId = clientId,
            paused = false,
            lastSeenAt = visto,
            blocked = bloqueada,
        )

    private val clientes = listOf(
        cliente("c-andre", "André Souza", "(34) 99811-2020"),
        cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp"),
        cliente("c-bruno", "Bruno Lima", "(34) 99444-5566"),
    )
    private val conversas = listOf(
        conversa("wa:andre", "André Souza", "c-andre"),
        conversa("wa:gustavo", "Gustavo Reis", "c-gustavo"),
        conversa("wa:bruno", "Bruno Lima", "c-bruno"),
        conversa("wa:thiago", "Thiago"),
        // Marcador de "bloquear antes de escrever": nunca é conversa de verdade (lastSeenAt 0).
        conversa("wa:marcador", "Carlos Mendes", visto = 0, bloqueada = true),
    )

    private fun reconhecer(
        vararg contatos: ContatoCelular,
        clientes: List<ClientEntity> = this.clientes,
        conversas: List<MessagingBindingEntity> = this.conversas,
        truncado: Boolean = false,
    ) = reconhecerContatos(contatos.toList(), clientes, conversas, truncado)

    @Test
    fun `andre is ja e cliente by phone`() {
        val resultado = reconhecer(
            contato("k-andre", "André Souza", "+55 34 99811-2020"),
            // Mesmo telefone escrito de outros jeitos: sem o 9, sem DDD, com zero de tronco.
            contato("k-a2", "André (trabalho)", "(34) 9811-2020"),
            contato("k-a3", "Dedé", "99811-2020"),
            contato("k-a4", "Dedé de novo", "034 99811-2020"),
            // Outro número do contato é que bate: o primeiro é de outra pessoa.
            contato("k-a5", "Dedé", "(34) 3232-1100", "34998112020"),
            contato("k-outro", "Carlos Mendes", "(34) 99321-4455"),
        )

        for (i in 0..4) assertEquals("contato $i", Reconhecimento.JaECliente("c-andre"), resultado[i].reconhecimento)
        assertEquals(Reconhecimento.Livre, resultado[5].reconhecimento)
    }

    @Test
    fun `phone match wins over name and the lowest client id wins a tie`() {
        val doisComMesmoTelefone = listOf(
            cliente("c-2", "Segundo", "(34) 99811-2020"),
            cliente("c-1", "Primeiro", "(34) 99811-2020"),
            cliente("c-sem", "Sem telefone", ""),
        )

        val resultado = reconhecer(
            contato("k-1", "Gustavo Reis", "(34) 99811-2020"),
            clientes = doisComMesmoTelefone + clientes.filter { it.id == "c-gustavo" }.map { it.copy(id = "c-3") },
        )

        // O nome é o de uma conversa de cliente sem telefone, mas o telefone já é de um cliente: o telefone manda.
        assertEquals(Reconhecimento.JaECliente("c-1"), resultado.single().reconhecimento)
    }

    @Test
    fun `cliente without phone never matches by phone`() {
        val resultado = reconhecer(contato("k-1", "Fulano de Tal", "(34) 99811-2020"), clientes = listOf(cliente("c-1", "Sem", ""), cliente("c-2", "Lixo", "abc")))

        assertEquals(Reconhecimento.Livre, resultado.single().reconhecimento)
    }

    @Test
    fun `gustavo is ja e cliente pelo whatsapp`() {
        val igual = reconhecer(contato("k-gustavo", "Gustavo Reis", "(34) 99555-0001")).single()
        // Maiúscula, espaço sem quebra e marcas invisíveis não mudam o nome.
        val outraGrafia = reconhecer(contato("k-g2", "\u202Agustavo\u00A0 REIS\u202C", "(34) 99555-0002")).single()

        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-gustavo"), igual.reconhecimento)
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-gustavo"), outraGrafia.reconhecimento)
        assertEquals("wa:gustavo", igual.conversaId)
    }

    @Test
    fun `name keeps accents when matching a conversation`() {
        val resultado = reconhecer(contato("k-1", "Gustavo Réis", "(34) 99555-0001"))

        assertEquals(Reconhecimento.Livre, resultado.single().reconhecimento)
    }

    @Test
    fun `a conversation whose client already has a phone is only ja conversou`() {
        val resultado = reconhecer(contato("k-bruno", "Bruno Lima", "(34) 99000-7777"))

        assertEquals(Reconhecimento.JaConversou("wa:bruno"), resultado.single().reconhecimento)
        assertEquals("wa:bruno", resultado.single().conversaId)
    }

    @Test
    fun `a conversation with no client is ja conversou`() {
        val resultado = reconhecer(contato("k-thiago", "Thiago", "(34) 99102-7744"))

        assertEquals(Reconhecimento.JaConversou("wa:thiago"), resultado.single().reconhecimento)
    }

    @Test
    fun `a doubt never links a phone to a client`() {
        val contatoGustavo = contato("k-gustavo", "Gustavo Reis", "(34) 99555-0001")

        // Dois contatos com o nome: qualquer um dos dois pode ser quem escreveu.
        val repetido = reconhecer(contatoGustavo, contato("k-g2", "Gustavo Reis", "(34) 99555-0002"))
        assertTrue(repetido.all { it.reconhecimento == Reconhecimento.JaConversou("wa:gustavo") })
        assertTrue(repetido.all { it.nomeRepetido })

        // Duas conversas com o mesmo nome levando a clientes diferentes.
        val doisClientes = reconhecer(
            contatoGustavo,
            clientes = clientes + cliente("c-gustavo-2", "Outro Gustavo", ""),
            conversas = conversas + conversa("wa:gustavo-2", "Gustavo Reis", "c-gustavo-2"),
        )
        assertEquals(Reconhecimento.JaConversou("wa:gustavo"), doisClientes.single().reconhecimento)

        // Uma conversa com o cliente e outra sem cliente.
        val umaSemCliente = reconhecer(contatoGustavo, conversas = conversas + conversa("wa:gustavo-3", "Gustavo Reis"))
        assertEquals(Reconhecimento.JaConversou("wa:gustavo"), umaSemCliente.single().reconhecimento)

        // A conversa aponta para um cliente que não existe mais.
        val orfa = reconhecer(contatoGustavo, clientes = clientes.filter { it.id != "c-gustavo" })
        assertEquals(Reconhecimento.JaConversou("wa:gustavo"), orfa.single().reconhecimento)
    }

    @Test
    fun `a provisional client of the robot is only someone who wrote`() {
        val provisorio = clientes.map { if (it.id == "c-gustavo") it.copy(nameConfirmed = false) else it }
        val resultado = reconhecer(contato("k-gustavo", "Gustavo Reis", "(34) 99555-0001"), clientes = provisorio).single()
        assertEquals(Reconhecimento.JaConversou("wa:gustavo"), resultado.reconhecimento)
        assertEquals("escolher Cliente confirma o cadastro dele", "c-gustavo", resultado.provisorioId)
    }

    @Test
    fun `a provisional client is only his own when nothing is in doubt`() {
        val eu = contato("k-gustavo", "Gustavo Reis", "(34) 99555-0001")
        fun com(telefone: String) = clientes.map { if (it.id == "c-gustavo") it.copy(nameConfirmed = false, phone = telefone) else it }

        val mesmoTelefone = reconhecer(eu, clientes = com("34 99555-0001")).single()
        assertEquals("o telefone dele no provisório não o faz cliente", Reconhecimento.JaConversou("wa:gustavo"), mesmoTelefone.reconhecimento)
        assertEquals("c-gustavo", mesmoTelefone.provisorioId)

        val outroTelefone = reconhecer(eu, clientes = com("(34) 98888-7777")).single()
        assertNull("outro telefone: pode ser outra pessoa", outroTelefone.provisorioId)

        val donoDoTelefone = com("") + ClientEntity("a-real", "Outro Nome", "(34) 99555-0001")
        val jaTem = reconhecer(eu, clientes = donoDoTelefone).single()
        assertEquals(Reconhecimento.JaECliente("a-real"), jaTem.reconhecimento)
        assertNull(jaTem.provisorioId)

        val homonimos = reconhecer(eu, contato("k-outro", "Gustavo Reis", "(34) 97777-0002"), clientes = com(""))
        assertTrue(homonimos.all { it.provisorioId == null })
    }

    @Test
    fun `two conversations of the same client with the same name still link to that client`() {
        val resultado = reconhecer(
            contato("k-gustavo", "Gustavo Reis", "(34) 99555-0001"),
            conversas = conversas + conversa("wa:gustavo-b", "Gustavo Reis", "c-gustavo", bloqueada = true),
        )

        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-gustavo"), resultado.single().reconhecimento)
        // A conversa escolhida é sempre a de menor id.
        assertEquals("wa:gustavo", resultado.single().conversaId)
    }

    @Test
    fun `marker of a contact never counts as a conversation`() {
        val resultado = reconhecer(contato("k-carlos", "Carlos Mendes", "(34) 99321-4455"))

        assertEquals(Reconhecimento.Livre, resultado.single().reconhecimento)
        assertEquals(null, resultado.single().conversaId)
    }

    @Test
    fun `a blocked real conversation still counts as a conversation`() {
        val resultado = reconhecer(
            contato("k-rodrigo", "Rodrigo Alves", "(34) 99888-1000"),
            conversas = conversas + conversa("wa:rodrigo", "Rodrigo Alves", bloqueada = true, visto = 500),
        )

        assertEquals(Reconhecimento.JaConversou("wa:rodrigo"), resultado.single().reconhecimento)
    }

    @Test
    fun `labels that cannot identify anyone never match`() {
        val conversasRuins = listOf(
            conversa("wa:til", "~Thiago"),
            conversa("wa:conv", "Conversa"),
            conversa("wa:num", "+55 34 99877-1203"),
            conversa("wa:vazio", "   "),
        )

        val resultado = reconhecer(
            contato("k-1", "Thiago", "(34) 99000-0001"),
            contato("k-2", "Conversa", "(34) 99000-0002"),
            // Contato sem nome: o celular mostra o número como nome.
            contato("k-3", "+55 34 99877-1203", "+55 34 99877-1203"),
            contato("k-4", "~Thiago", "(34) 99000-0004"),
            conversas = conversasRuins,
        )

        assertTrue(resultado.all { it.reconhecimento == Reconhecimento.Livre && it.conversaId == null })
    }

    @Test
    fun `rafael twice disables bloquear but not cliente`() {
        val resultado = reconhecer(
            contato("k-rafael-1", "Rafael", "(34) 99771-0045"),
            contato("k-rafael-2", "rafael ", "(34) 99602-3318"),
            contato("k-paulo", "Paulo Freitas", "(34) 99876-1122"),
        )

        val rafaels = resultado.take(2)
        assertTrue(rafaels.all { it.nomeRepetido })
        assertTrue(rafaels.none { it.bloquearLiberado })
        // Cliente continua liberado: eles não são reconhecidos como ninguém, então podem virar clientes.
        assertTrue(rafaels.all { it.reconhecimento == Reconhecimento.Livre })
        assertFalse(resultado[2].nomeRepetido)
        assertTrue(resultado[2].bloquearLiberado)
    }

    @Test
    fun `paulo with two numbers is marked`() {
        val resultado = reconhecer(
            contato("k-paulo", "Paulo Freitas", "(34) 99876-1122", "(34) 3214-5566"),
            // O mesmo telefone escrito duas vezes não é "2 números".
            contato("k-andre-2", "Renato Dias", "(34) 99100-2000", "+55 34 99100-2000"),
            contato("k-um", "Marcos Silva", "(34) 99200-3000"),
        )

        assertTrue(resultado[0].doisNumeros)
        assertFalse(resultado[1].doisNumeros)
        assertFalse(resultado[2].doisNumeros)
    }

    @Test
    fun `ja conversaram counts contacts whose name matches a conversation`() {
        val lista = reconhecer(
            contato("k-andre", "André Souza", "(34) 99811-2020"),
            contato("k-carlos", "Carlos Mendes", "(34) 99321-4455"),
            contato("k-gustavo", "Gustavo Reis", "(34) 99555-0001"),
            contato("k-thiago", "Thiago", "(34) 99102-7744"),
            contato("k-paulo", "Paulo Freitas", "(34) 99876-1122", "(34) 3214-5566"),
            contato("k-rafael-1", "Rafael", "(34) 99771-0045"),
            contato("k-rafael-2", "Rafael", "(34) 99602-3318"),
        )

        val contagens = contagensContatos(lista, busca = "", escolhidos = setOf("k-carlos", "k-paulo", "k-sumiu"))

        // André (cliente) também conversou; Carlos só tem marcador, Paulo e os Rafael nunca escreveram.
        assertEquals(ContatosContagens(todos = 7, jaConversaram = 3, escolhidos = 2), contagens)
    }

    @Test
    fun `counts follow the search except escolhidos`() {
        val lista = reconhecer(
            contato("k-andre", "André Souza", "(34) 99811-2020"),
            contato("k-rafael-1", "Rafael", "(34) 99771-0045"),
            contato("k-rafael-2", "Rafael", "(34) 99602-3318"),
            contato("k-thiago", "Thiago", "(34) 99102-7744"),
        )
        val escolhidos = setOf("k-andre", "k-thiago")

        assertEquals(ContatosContagens(2, 0, 2), contagensContatos(lista, "rafael", escolhidos))
        assertEquals(ContatosContagens(1, 1, 2), contagensContatos(lista, "ANDRE", escolhidos))
        assertEquals(ContatosContagens(0, 0, 2), contagensContatos(lista, "Zezinho", escolhidos))
        // Pelo número: com máscara, sem máscara, com +55 e sem o 9.
        assertEquals(listOf("k-andre"), buscarContatos(lista, "99811").map { it.chave })
        assertEquals(listOf("k-andre"), buscarContatos(lista, "+55 34 99811-2020").map { it.chave })
        assertEquals(listOf("k-andre"), buscarContatos(lista, "3498112020").map { it.chave })
        assertEquals(4, buscarContatos(lista, "   ").size)
    }

    @Test
    fun `empty inputs give empty or free results`() {
        assertTrue(reconhecerContatos(emptyList(), clientes, conversas, truncado = false).isEmpty())
        val semNada = reconhecerContatos(listOf(contato("k-1", "Fulano", "(34) 99000-0001")), emptyList(), emptyList(), truncado = false)
        assertEquals(Reconhecimento.Livre, semNada.single().reconhecimento)
        assertEquals(ContatosContagens(0, 0, 0), contagensContatos(emptyList(), "", emptySet()))
    }

    @Test
    fun `result keeps the order and the size of the contacts`() {
        val entrada = listOf(
            contato("k-z", "Zeca Teste", "(34) 99000-0001"),
            contato("k-a", "André Souza", "(34) 99811-2020"),
            contato("k-m", "Marcos Silva", "(34) 99000-0003"),
        )

        assertEquals(entrada, reconhecerContatos(entrada, clientes, conversas, truncado = false).map { it.contato })
    }

    @Test
    fun `phone lookup by index gives the same answer as comparing with every client`() {
        val random = Random(20261220)
        val base = (0 until 40).map { "34" + (if (it % 4 == 0) "3" else "9") + "%08d".format(random.nextInt(90_000_000) + 10_000_000) }
        val formatos: List<(String) -> String> = listOf(
            { it },
            { "(${it.take(2)}) ${it.drop(2).take(5)}-${it.drop(7)}" },
            { "+55 ${it.take(2)} ${it.drop(2)}" },
            { "0${it}" },
            { it.drop(2) },
            { it.take(2) + it.drop(3) },
            { it.drop(3) },
            { "+1 202 " + it.takeLast(7) },
            { it.takeLast(5) },
            { "+55 12" },
            { "(11) abc" },
        )
        fun qualquer() = formatos[random.nextInt(formatos.size)](base[random.nextInt(base.size)])
        val todosClientes = (0 until 60).map { cliente("c-%02d".format(it), "Cliente $it", if (it % 9 == 0) "" else qualquer()) }
        val todosContatos = (0 until 300).map { i ->
            contato("k-$i", "Contato $i", *Array(1 + random.nextInt(3)) { qualquer() })
        }

        val resultado = reconhecerContatos(todosContatos, todosClientes, emptyList(), truncado = false)

        var achados = 0
        for ((i, contato) in todosContatos.withIndex()) {
            val esperado = todosClientes.sortedBy { it.id }
                .firstOrNull { cliente -> contato.numeros.any { phonesMatchForComparison(cliente.phone, it.numero) } }
            val obtido = (resultado[i].reconhecimento as? Reconhecimento.JaECliente)?.clientId
            assertEquals("contato $i ${contato.numeros.map { it.numero }}", esperado?.id, obtido)
            if (esperado != null) achados++
        }
        // O teste só vale se houve casamentos de verdade, em vários formatos.
        assertTrue("achados=$achados", achados > 20)
    }

    @Test
    fun `operator code number is recognized through the normalized number`() {
        val resultado = reconhecer(
            ContatoCelular(1, "k-a", "Dedé", listOf(NumeroContato("015 34 99811-2020", "+5534998112020", 2, null))),
            // O NUMBER já veio trocado pelo normalizado porque o original era recusado.
            ContatoCelular(2, "k-b", "Dedé 2", listOf(NumeroContato("+5534998112020", "+5534998112020", 2, null))),
        )

        assertEquals(Reconhecimento.JaECliente("c-andre"), resultado[0].reconhecimento)
        assertEquals(Reconhecimento.JaECliente("c-andre"), resultado[1].reconhecimento)
    }

    @Test
    fun `normalized number never creates a match with the wrong area code`() {
        val resultado = reconhecer(
            // Operadora + DDD 31: o André é DDD 34.
            ContatoCelular(1, "k-a", "Dedé", listOf(NumeroContato("015 31 99811-2020", "+5531998112020", 2, null))),
            // Normalizado sem o "+" não vale, mesmo apontando para o telefone do André.
            ContatoCelular(2, "k-b", "Dedé 2", listOf(NumeroContato("(31) 99811-2020", "5534998112020", 2, null))),
            // Normalizado de outro país.
            ContatoCelular(3, "k-c", "Dedé 3", listOf(NumeroContato("015 99811-2020", "+14155550143", 2, null))),
        )

        assertTrue(resultado.all { it.reconhecimento == Reconhecimento.Livre })
    }

    @Test
    fun `same phone written two ways in one contact is not two numbers`() {
        val resultado = reconhecer(
            ContatoCelular(1, "k-a", "André (a)", listOf(NumeroContato("99811-2020", null, 2, null), NumeroContato("(34) 99811-2020", null, 2, null))),
            ContatoCelular(2, "k-b", "André (b)", listOf(NumeroContato("(34) 99811-2020", null, 2, null), NumeroContato("015 34 99811-2020", "+5534998112020", 2, null))),
            ContatoCelular(3, "k-c", "Paulo", listOf(NumeroContato("(34) 99811-2020", null, 2, null), NumeroContato("(31) 99811-2020", null, 2, null))),
        )

        assertFalse(resultado[0].doisNumeros)
        assertFalse(resultado[1].doisNumeros)
        assertTrue(resultado[2].doisNumeros)
    }

    @Test
    fun `contact with a block marker brings the marker id without changing the category`() {
        val marcadorDoCarlos = conversa(preBlockId("k-carlos"), "Carlos Mendes", visto = 0, bloqueada = true)
        val marcadorDoAndre = conversa(preBlockId("cliente:c-andre"), "André Souza", clientId = "c-andre", visto = 0, bloqueada = true)
        // Conversa de verdade com o mesmo id não é marcador (lastSeenAt maior que zero).
        val conversaComIdDeMarcador = conversa(preBlockId("k-thiago"), "Thiago", visto = 10, bloqueada = true)

        val resultado = reconhecer(
            contato("k-carlos", "Carlos Mendes", "(34) 99321-4455"),
            contato("k-andre", "André Souza", "(34) 99811-2020"),
            contato("k-thiago", "Thiago", "(34) 99102-7744"),
            contato("k-livre", "Fulano de Tal", "(34) 99000-0001"),
            conversas = conversas + marcadorDoCarlos + marcadorDoAndre + conversaComIdDeMarcador,
        )

        assertEquals(preBlockId("k-carlos"), resultado[0].marcadorId)
        assertEquals(Reconhecimento.Livre, resultado[0].reconhecimento)
        // Quem já é cliente e foi bloqueado pelo cliente: o marcador tem a semente do cliente.
        assertEquals(preBlockId("cliente:c-andre"), resultado[1].marcadorId)
        assertEquals(Reconhecimento.JaECliente("c-andre"), resultado[1].reconhecimento)
        assertEquals(null, resultado[2].marcadorId)
        assertEquals(null, resultado[3].marcadorId)
    }

    @Test
    fun `orphan marker found only by name does not hide a contact whose conversation is still attended`() {
        val orfao = conversa(preBlockId("cliente:c-removido"), "Thiago", visto = 0, bloqueada = true)
        val thiago = contato("k-thiago", "Thiago", "(34) 99102-7744")

        val atendida = reconhecer(thiago, conversas = conversas + orfao).single()
        assertEquals("a conversa dele segue atendida: não pode dizer que já está bloqueado", null, atendida.marcadorId)

        val bloqueada = conversas.filter { it.conversationId != "wa:thiago" } +
            conversa("wa:thiago", "Thiago", bloqueada = true) + orfao
        assertEquals(orfao.conversationId, reconhecer(thiago, conversas = bloqueada).single().marcadorId)

        val semConversa = conversas.filter { it.conversationId != "wa:thiago" } + orfao
        assertEquals(orfao.conversationId, reconhecer(thiago, conversas = semConversa).single().marcadorId)
    }

    @Test
    fun `a provisional robot client with two conversations has null provisorioId`() {
        val provisorio = clientes.map { if (it.id == "c-gustavo") it.copy(nameConfirmed = false) else it }
        val eu = contato("k-gustavo", "Gustavo Reis", "(34) 99555-0001")

        // Duas conversas do mesmo cadastro provisório com nomes diferentes.
        val nomesDiferentes = reconhecer(
            eu,
            clientes = provisorio,
            conversas = conversas + conversa("wa:gustavo-outro", "Gustavo Trabalho", "c-gustavo"),
        ).single()
        assertEquals(Reconhecimento.JaConversou("wa:gustavo"), nomesDiferentes.reconhecimento)
        assertNull("cadastro provisório com duas conversas não pode ser confirmado automaticamente", nomesDiferentes.provisorioId)

        // Duas conversas do mesmo cadastro provisório com o mesmo nome.
        val mesmoNome = reconhecer(
            eu,
            clientes = provisorio,
            conversas = conversas + conversa("wa:gustavo-2", "Gustavo Reis", "c-gustavo"),
        ).single()
        assertEquals(Reconhecimento.JaConversou("wa:gustavo"), mesmoNome.reconhecimento)
        assertNull(mesmoNome.provisorioId)
    }

    @Test
    fun `same person twice with same name and same single phone is not repeated`() {
        val provisorio = clientes.map { if (it.id == "c-gustavo") it.copy(nameConfirmed = false) else it }
        val resultado = reconhecer(
            contato("k-g1", "Gustavo Reis", "(34) 99555-0001"),
            contato("k-g2", "gustavo  REIS", "+55 34 99555-0001"),
            clientes = provisorio,
        )

        assertTrue(resultado.none { it.nomeRepetido })
        assertTrue(resultado.all { it.bloquearLiberado })
        assertTrue(resultado.all { it.provisorioId == "c-gustavo" })
    }

    @Test
    fun `same name with different phones, two numbers, or area code conflict stays repeated`() {
        val provisorio = clientes.map { if (it.id == "c-gustavo") it.copy(nameConfirmed = false) else it }

        val umComDois = reconhecer(
            contato("k-g1", "Gustavo Reis", "(34) 99555-0001"),
            contato("k-g2", "Gustavo Reis", "(34) 99555-0001", "(34) 3232-5000"),
            clientes = provisorio,
        )
        assertTrue(umComDois.all { it.nomeRepetido && !it.bloquearLiberado && it.provisorioId == null })

        // Contato sem DDD contra dois DDDs diferentes: comparação par a par pega o conflito entre DDD 34 e DDD 11.
        val conflitoDdd = reconhecer(
            contato("k-g0", "Gustavo Reis", "99555-0001"),
            contato("k-g1", "Gustavo Reis", "(34) 99555-0001"),
            contato("k-g2", "Gustavo Reis", "(11) 99555-0001"),
            clientes = provisorio,
        )
        assertTrue(conflitoDdd.all { it.nomeRepetido && !it.bloquearLiberado && it.provisorioId == null })

        // Um contato sem DDD contra outro com DDD também é dúvida: continua homônimo e não confirma o provisório.
        val provDdd11 = clientes.map { if (it.id == "c-gustavo") it.copy(nameConfirmed = false, phone = "(11) 99555-0001") else it }
        val semDddContraDdd = reconhecer(
            contato("k-g0", "Gustavo Reis", "99555-0001"),
            contato("k-g1", "Gustavo Reis", "(34) 99555-0001"),
            clientes = provDdd11,
        )
        assertTrue(semDddContraDdd.all { it.nomeRepetido && !it.bloquearLiberado && it.provisorioId == null })
    }

    @Test
    fun `same name with normalized area code and another area code or missing area code stays homonym`() {
        val joaoNorm34 = ContatoCelular(1, "k-j1", "João", listOf(NumeroContato("99000-1111", "+5534990001111", 2, null)))
        val joaoDdd11 = contato("k-j2", "João", "(11) 99000-1111")
        val joaoDdd34 = contato("k-j3", "João", "(34) 99000-1111")
        val joaoSemDdd = contato("k-j4", "João", "99000-1111")
        val joaoSemDddSemNove = contato("k-j5", "João", "9000-1111")

        // Forma sem DDD nunca casa quando os dois lados têm DDD (inclusive pelo número normalizado).
        assertFalse(saoMesmaPessoa(listOf(joaoNorm34, joaoDdd11)))
        val dddsDiferentes = reconhecer(joaoNorm34, joaoDdd11)
        assertTrue(dddsDiferentes.all { it.nomeRepetido && !it.bloquearLiberado })

        // Mesmo DDD (um via normalizado, outro explícito): continua sendo a mesma pessoa.
        assertTrue(saoMesmaPessoa(listOf(joaoNorm34, joaoDdd34)))
        val mesmoDdd = reconhecer(joaoNorm34, joaoDdd34)
        assertTrue(mesmoDdd.none { it.nomeRepetido } && mesmoDdd.all { it.bloquearLiberado })

        // Um sem DDD contra outro com DDD: dúvida, continua homônimo.
        assertFalse(saoMesmaPessoa(listOf(joaoSemDdd, joaoDdd34)))
        assertFalse(saoMesmaPessoa(listOf(joaoSemDdd, joaoNorm34)))
        val umSemDdd = reconhecer(joaoSemDdd, joaoDdd34)
        assertTrue(umSemDdd.all { it.nomeRepetido && !it.bloquearLiberado })

        // Nenhum dos dois tem DDD: continua contando como uma pessoa.
        assertTrue(saoMesmaPessoa(listOf(joaoSemDdd, joaoSemDddSemNove)))
    }

    @Test
    fun `block marker on one duplicate of the same person is also seen on the other`() {
        val marcador = conversa(preBlockId("k-g1"), "João", visto = 0, bloqueada = true)
        val resultado = reconhecer(
            contato("k-g1", "João", "(34) 99000-1111"),
            contato("k-g2", "João", "+55 34 99000-1111"),
            conversas = conversas + marcador,
        )

        assertTrue(resultado.none { it.nomeRepetido })
        assertTrue(resultado.all { it.marcadorId == preBlockId("k-g1") })
    }

    @Test
    fun `contact typed without area code normalized to 34 never matches or confirms a 11 client with the same subscriber`() {
        val contatoMg = ContatoCelular(1L, "k-maria", "Maria", listOf(NumeroContato("99877-1203", "+5534998771203", 2, null)))
        val clienteSp = cliente("c-sp", "Maria SP", "(11) 99877-1203")
        val clienteMg = cliente("c-mg", "Maria MG", "(34) 99877-1203")
        val clienteSemDdd = cliente("c-sem", "Maria Sem DDD", "99877-1203")

        // Contra cliente confirmado (11): não é cliente.
        val contraSp = reconhecer(contatoMg, clientes = listOf(clienteSp), conversas = emptyList()).single()
        assertEquals(Reconhecimento.Livre, contraSp.reconhecimento)

        // Contra cliente provisório (11) com mesmo nome na conversa: não é cliente e não confirma provisório.
        val provSp = cliente("c-prov-sp", "Maria", "(11) 99877-1203", source = "whatsapp", confirmado = false)
        val convMaria = conversa("wa:maria", "Maria", "c-prov-sp")
        val contraProvSp = reconhecer(contatoMg, clientes = listOf(provSp), conversas = listOf(convMaria)).single()
        assertEquals(Reconhecimento.JaConversou("wa:maria"), contraProvSp.reconhecimento)
        assertNull("DDD 34 (normalizado) não pode confirmar provisório de DDD 11", contraProvSp.provisorioId)

        // Mesmo DDD (34): continua reconhecendo cliente e confirmando provisório.
        val contraMg = reconhecer(contatoMg, clientes = listOf(clienteMg), conversas = emptyList()).single()
        assertEquals(Reconhecimento.JaECliente("c-mg"), contraMg.reconhecimento)
        val provMg = cliente("c-prov-mg", "Maria", "(34) 99877-1203", source = "whatsapp", confirmado = false)
        val convMariaMg = conversa("wa:maria", "Maria", "c-prov-mg")
        val contraProvMg = reconhecer(contatoMg, clientes = listOf(provMg), conversas = listOf(convMariaMg)).single()
        assertEquals(Reconhecimento.JaConversou("wa:maria"), contraProvMg.reconhecimento)
        assertEquals("c-prov-mg", contraProvMg.provisorioId)

        // Só um lado com DDD: segue a regra de mesmoTelefone e continua casando.
        val contraSemDdd = reconhecer(contatoMg, clientes = listOf(clienteSemDdd), conversas = emptyList()).single()
        assertEquals(Reconhecimento.JaECliente("c-sem"), contraSemDdd.reconhecimento)
        val contatoSemDdd = contato("k-sem", "Maria", "99877-1203")
        val semDddContraSp = reconhecer(contatoSemDdd, clientes = listOf(clienteSp), conversas = emptyList()).single()
        assertEquals(Reconhecimento.JaECliente("c-sp"), semDddContraSp.reconhecimento)
    }

    @Test
    fun `phone lookup by index with normalized numbers gives the same answer as mesmoTelefone`() {
        val random = Random(20261222)
        val ddds = listOf("34", "11", "21")
        val assinantes = (0 until 20).map { (if (it % 4 == 0) "3" else "9") + "%08d".format(random.nextInt(90_000_000) + 10_000_000) }
        fun telefoneCliente(): String {
            val ass = assinantes[random.nextInt(assinantes.size)]
            val ddd = ddds[random.nextInt(ddds.size)]
            return when (random.nextInt(9)) {
                0 -> "($ddd) ${ass.take(5)}-${ass.drop(5)}"
                1 -> "+55 $ddd $ass"
                2 -> ass
                3 -> if (ass.startsWith("9")) "($ddd) ${ass.drop(1)}" else "($ddd) $ass"
                4 -> "0$ddd $ass,12"
                5 -> "+1 415 ${ass.takeLast(7)}"
                6 -> ass.takeLast(5)
                7 -> ""
                else -> "+55 12"
            }
        }
        fun numeroContato(): NumeroContato {
            val ass = assinantes[random.nextInt(assinantes.size)]
            val ddd = ddds[random.nextInt(ddds.size)]
            val dddNorm = ddds[random.nextInt(ddds.size)]
            val texto = when (random.nextInt(6)) {
                0 -> ass
                1 -> "($ddd) $ass"
                2 -> "+55 $ddd $ass"
                3 -> "+1 415 ${ass.takeLast(7)}"
                4 -> ass.takeLast(5)
                else -> "015 $ddd $ass"
            }
            val normalizado = when (random.nextInt(3)) {
                0 -> "+55$dddNorm$ass"
                1 -> "+1415${ass.takeLast(7)}"
                else -> null
            }
            return NumeroContato(texto, normalizado, 2, null)
        }
        val todosClientes = (0 until 50).map { cliente("c-%02d".format(it), "Cliente $it", telefoneCliente()) }
        val todosContatos = (0 until 250).map { i ->
            ContatoCelular(i.toLong(), "k-$i", "Contato $i", List(1 + random.nextInt(2)) { numeroContato() })
        }

        val resultado = reconhecerContatos(todosContatos, todosClientes, emptyList(), truncado = false)

        var achados = 0
        var conflitosDdd = 0
        for ((i, contato) in todosContatos.withIndex()) {
            val esperado = todosClientes.sortedBy { it.id }.firstOrNull { cli ->
                val alvo = NumeroContato(cli.phone, null, 0, null)
                contato.numeros.any { mesmoTelefone(it, alvo) }
            }
            val obtido = (resultado[i].reconhecimento as? Reconhecimento.JaECliente)?.clientId
            assertEquals("contato $i ${contato.numeros}", esperado?.id, obtido)
            if (esperado != null) {
                achados++
            } else {
                val casariaSemFiltro = todosClientes.any { cli ->
                    contato.numeros.any { n -> n.formasParaComparar().any { phonesMatchForComparison(cli.phone, it) } }
                }
                if (casariaSemFiltro) conflitosDdd++
            }
        }
        assertTrue("achados=$achados", achados > 20)
        assertTrue("conflitosDdd=$conflitosDdd", conflitosDdd > 10)
    }

    @Test
    fun `confirmed client without phone whose chat label is a phone number matches as ja e cliente pelo whatsapp`() {
        val lucas = cliente("c-lucas", "Lucas Prado", "", source = "whatsapp", confirmado = true)
        val chatNumero = conversa("wa:lucas", "+55 34 99610-3344", "c-lucas")

        // Nome diferente na agenda, máscara diferente e sem o 9º dígito.
        val mascara = reconhecer(
            contato("k-1", "Lucas Vizinho", "(34) 99610-3344"),
            clientes = listOf(lucas),
            conversas = listOf(chatNumero),
        ).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-lucas"), mascara.reconhecimento)

        val semNono = reconhecer(
            contato("k-2", "Lucas Vizinho", "(34) 9610-3344"),
            clientes = listOf(lucas),
            conversas = listOf(chatNumero),
        ).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-lucas"), semNono.reconhecimento)

        // DDD vindo só do número normalizado e rótulo com marcas invisíveis e hífen sem quebra.
        val viaNormalizado = reconhecer(
            ContatoCelular(1L, "k-3", "Lucas Vizinho", listOf(NumeroContato("99610-3344", "+5534996103344", 2, null))),
            clientes = listOf(lucas),
            conversas = listOf(conversa("wa:lucas-inv", "\u202A+55 34\u00A099610\u20113344\u202C", "c-lucas")),
        ).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-lucas"), viaNormalizado.reconhecimento)

        // Duas conversas reais do mesmo cliente (uma bloqueada) ainda casam com ele.
        val duasDoMesmo = reconhecer(
            contato("k-4", "Lucas Vizinho", "(34) 99610-3344"),
            clientes = listOf(lucas),
            conversas = listOf(chatNumero, conversa("wa:lucas-b", "(34) 99610-3344", "c-lucas", bloqueada = true)),
        ).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-lucas"), duasDoMesmo.reconhecimento)

        // Mesmo contato duplicado na agenda (mesmo nome e mesmo número único): mesma pessoa, ambos casam.
        val duplicata = reconhecer(
            contato("k-d1", "Lucas Vizinho", "(34) 99610-3344"),
            contato("k-d2", "lucas  VIZINHO", "+55 34 99610-3344"),
            clientes = listOf(lucas),
            conversas = listOf(chatNumero),
        )
        assertTrue(duplicata.all { it.reconhecimento == Reconhecimento.JaEClientePeloWhatsApp("c-lucas") })
    }

    @Test
    fun `phone-label chat requires matching area code on both sides`() {
        val lucas = cliente("c-lucas", "Lucas Prado", "", source = "whatsapp", confirmado = true)
        val chatDdd34 = conversa("wa:lucas", "+55 34 99610-3344", "c-lucas")
        val chatSemDdd = conversa("wa:sem-ddd", "99610-3344", "c-lucas")

        // Controle: DDD 34 dos dois lados casa.
        val igual = reconhecer(contato("k-ok", "Lucas Vizinho", "(34) 99610-3344"), clientes = listOf(lucas), conversas = listOf(chatDdd34)).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-lucas"), igual.reconhecimento)

        // DDD diferente (explícito ou pelo número normalizado).
        val dddDiferente = reconhecer(contato("k-11", "Lucas SP", "(11) 99610-3344"), clientes = listOf(lucas), conversas = listOf(chatDdd34)).single()
        assertEquals(Reconhecimento.Livre, dddDiferente.reconhecimento)
        val normOutroDdd = reconhecer(
            ContatoCelular(1L, "k-norm11", "Lucas SP", listOf(NumeroContato("99610-3344", "+5511996103344", 2, null))),
            clientes = listOf(lucas),
            conversas = listOf(chatDdd34),
        ).single()
        assertEquals(Reconhecimento.Livre, normOutroDdd.reconhecimento)

        // Sem DDD no contato, sem DDD na conversa, ou sem DDD nos dois.
        val contatoSemDdd = reconhecer(contato("k-sem", "Lucas", "99610-3344"), clientes = listOf(lucas), conversas = listOf(chatDdd34)).single()
        assertEquals(Reconhecimento.Livre, contatoSemDdd.reconhecimento)
        val conversaSemDdd = reconhecer(contato("k-34", "Lucas", "(34) 99610-3344"), clientes = listOf(lucas), conversas = listOf(chatSemDdd)).single()
        assertEquals(Reconhecimento.Livre, conversaSemDdd.reconhecimento)
        val ambosSemDdd = reconhecer(contato("k-sem2", "Lucas", "99610-3344"), clientes = listOf(lucas), conversas = listOf(chatSemDdd)).single()
        assertEquals(Reconhecimento.Livre, ambosSemDdd.reconhecimento)
    }

    @Test
    fun `phone-label chat stays livre for two clients, unattached chat, or client with another phone, and marks provisional as ja conversou`() {
        val lucas = cliente("c-lucas", "Lucas Prado", "", source = "whatsapp", confirmado = true)
        val outro = cliente("c-outro", "Outro Cliente", "", source = "whatsapp", confirmado = true)
        val chatLucas = conversa("wa:lucas", "+55 34 99610-3344", "c-lucas")
        val contatoLucas = contato("k-lucas", "Lucas Vizinho", "(34) 99610-3344")

        // Controle: um único cliente confirmado sem telefone casa.
        val controle = reconhecer(contatoLucas, clientes = listOf(lucas), conversas = listOf(chatLucas)).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-lucas"), controle.reconhecimento)

        // Dois clientes: duas conversas com o mesmo número levando a clientes diferentes.
        val doisClientes = reconhecer(
            contatoLucas,
            clientes = listOf(lucas, outro),
            conversas = listOf(chatLucas, conversa("wa:outro", "(34) 99610-3344", "c-outro")),
        ).single()
        assertEquals(Reconhecimento.Livre, doisClientes.reconhecimento)

        // Dois clientes via contato de dois números: cada número casa com um cliente diferente.
        val doisNumerosDoisClientes = reconhecer(
            contato("k-dois", "Lucas Vizinho", "(34) 99610-3344", "(34) 99610-5566"),
            clientes = listOf(lucas, outro),
            conversas = listOf(chatLucas, conversa("wa:outro2", "+55 34 99610-5566", "c-outro")),
        ).single()
        assertEquals(Reconhecimento.Livre, doisNumerosDoisClientes.reconhecimento)

        // Conversa sem cliente junto da conversa do cliente.
        val semClienteJunto = reconhecer(
            contatoLucas,
            clientes = listOf(lucas),
            conversas = listOf(chatLucas, conversa("wa:solta", "+55 34 99610-3344", null)),
        ).single()
        assertEquals(Reconhecimento.Livre, semClienteJunto.reconhecimento)

        // Conversa órfã (aponta para cliente que não existe).
        val orfa = reconhecer(contatoLucas, clientes = emptyList(), conversas = listOf(chatLucas)).single()
        assertEquals(Reconhecimento.Livre, orfa.reconhecimento)

        // Cliente provisório do robô (nome não confirmado): continua com escolha na lista (D3), mas já aparece como quem
        // conversou e expõe provisorioId para aproveitar o cadastro ao marcar Cliente.
        val provisorio = reconhecer(
            contatoLucas,
            clientes = listOf(lucas.copy(nameConfirmed = false)),
            conversas = listOf(chatLucas),
        ).single()
        assertEquals(Reconhecimento.JaConversou("wa:lucas"), provisorio.reconhecimento)
        assertEquals("wa:lucas", provisorio.conversaId)
        assertEquals("c-lucas", provisorio.provisorioId)
        assertNull(provisorio.numeroDoRotulo)

        // Cliente confirmado que já tem outro telefone cadastrado.
        val jaComOutroTelefone = reconhecer(
            contatoLucas,
            clientes = listOf(lucas.copy(phone = "(34) 98888-7777")),
            conversas = listOf(chatLucas),
        ).single()
        assertEquals(Reconhecimento.Livre, jaComOutroTelefone.reconhecimento)
    }

    @Test
    fun `phone-label chat rejects shared number or repeated name and ignores pre-block markers`() {
        val lucas = cliente("c-lucas", "Lucas Prado", "", source = "whatsapp", confirmado = true)
        val chatLucas = conversa("wa:lucas", "+55 34 99610-3344", "c-lucas")
        val contatoLucas = contato("k-lucas", "Lucas Vizinho", "(34) 99610-3344")

        // Marcador de bloqueio com o mesmo número (e sem cliente) não conta como conversa e não impede o casamento.
        val marcadorSemCliente = conversa("wa:m1", "+55 34 99610-3344", clientId = null, visto = 0, bloqueada = true)
        val comMarcadorJunto = reconhecer(
            contatoLucas,
            clientes = listOf(lucas),
            conversas = listOf(chatLucas, marcadorSemCliente),
        ).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-lucas"), comMarcadorJunto.reconhecimento)

        // Marcador órfão com o nome dele: a conversa achada pelo telefone segue atendida, então não aparece "já bloqueado".
        val orfaoDoNome = conversa(preBlockId("cliente:c-removido"), "Lucas Vizinho", visto = 0, bloqueada = true)
        val comOrfao = reconhecer(contatoLucas, clientes = listOf(lucas), conversas = listOf(chatLucas, orfaoDoNome)).single()
        assertEquals(null, comOrfao.marcadorId)

        // Só o marcador (ligado ao cliente, mas sem conversa real) não casa.
        val soMarcador = reconhecer(
            contatoLucas,
            clientes = listOf(lucas),
            conversas = listOf(conversa("wa:m2", "+55 34 99610-3344", clientId = "c-lucas", visto = 0, bloqueada = true)),
        ).single()
        assertEquals(Reconhecimento.Livre, soMarcador.reconhecimento)

        // Outro contato com nome diferente e mesmo número (com DDD): ambos ficam livres.
        val outroComMesmoNumero = reconhecer(
            contatoLucas,
            contato("k-trab", "Lucas Trabalho", "+55 34 99610-3344"),
            clientes = listOf(lucas),
            conversas = listOf(chatLucas),
        )
        assertTrue(outroComMesmoNumero.all { it.reconhecimento == Reconhecimento.Livre })

        // Outro contato com nome diferente e o mesmo número SEM DDD (mesmoTelefone): dúvida, fica livre.
        val outroSemDdd = reconhecer(
            contatoLucas,
            contato("k-casa", "Lucas Casa", "99610-3344"),
            clientes = listOf(lucas),
            conversas = listOf(chatLucas),
        )
        assertTrue(outroSemDdd.all { it.reconhecimento == Reconhecimento.Livre })

        // Outro contato com nome diferente mas DDD diferente: mesmoTelefone é falso, então Lucas continua casando.
        val outroDddDiferente = reconhecer(
            contatoLucas,
            contato("k-sp", "Lucas SP", "(11) 99610-3344"),
            clientes = listOf(lucas),
            conversas = listOf(chatLucas),
        )
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-lucas"), outroDddDiferente[0].reconhecimento)
        assertEquals(Reconhecimento.Livre, outroDddDiferente[1].reconhecimento)

        // Nome repetido na agenda (!repetido): mesmo tendo o número da conversa, fica livre.
        val nomeRepetido = reconhecer(
            contato("k-r1", "Rafael", "(34) 99610-3344"),
            contato("k-r2", "Rafael", "(34) 99000-1122"),
            clientes = listOf(lucas),
            conversas = listOf(chatLucas),
        )
        assertTrue(nomeRepetido.all { it.nomeRepetido && it.reconhecimento == Reconhecimento.Livre })
    }

    @Test
    fun `phone-label lookup by index gives the same answer as scanning every conversation and contact`() {
        val random = Random(20261223)
        val ddds = listOf("34", "11", "21")
        val assinantesLimpos = (0 until 10).map { "99100%04d".format(it) }
        val assinantesMistos = (10 until 25).map { (if (it % 4 == 0) "3210" else "99100") + "%04d".format(it) }
        val clientesBase = (0 until 20).map { i ->
            cliente(
                id = "c-%02d".format(i),
                nome = "Cliente $i",
                telefone = if (i >= 17) "(34) 98800-%04d".format(i) else "",
                source = "whatsapp",
                confirmado = i !in 14..16,
            )
        }
        val conversasBase = ArrayList<MessagingBindingEntity>()
        // 10 conversas limpas (assinantes 0..9) garantem casamentos reais em vários formatos.
        for (i in 0 until 10) {
            val ass = assinantesLimpos[i]
            val rotulo = when (i % 4) {
                0 -> "+55 34 ${ass.take(5)}-${ass.drop(5)}"
                1 -> "(34) ${ass.drop(1).take(4)}-${ass.drop(5)}"
                2 -> "034 $ass"
                else -> "\u202A+55 34\u00A0${ass.take(5)}\u2011${ass.drop(5)}\u202C"
            }
            conversasBase += conversa("wa:limpa-$i", rotulo, "c-%02d".format(i))
        }
        // Conversas variadas sobre os assinantes 10..24: sem cliente, marcadores, sem DDD, outros DDDs e clientes repetidos.
        for (i in 0 until 35) {
            val ass = assinantesMistos[random.nextInt(assinantesMistos.size)]
            val ddd = ddds[random.nextInt(ddds.size)]
            val rotulo = when (random.nextInt(5)) {
                0 -> "+55 $ddd $ass"
                1 -> "($ddd) $ass"
                2 -> ass
                3 -> "+1 415 ${ass.takeLast(7)}"
                else -> "Conversa $i"
            }
            val cid = when (random.nextInt(4)) {
                0 -> null
                else -> clientesBase[random.nextInt(clientesBase.size)].id
            }
            val marcador = i % 7 == 0
            conversasBase += conversa("wa:mista-$i", rotulo, cid, visto = if (marcador) 0L else 1_000L, bloqueada = marcador)
        }

        val todosContatos = ArrayList<ContatoCelular>()
        for (i in 0 until 10) {
            val ass = assinantesLimpos[i]
            val numero = when (i % 3) {
                0 -> NumeroContato("(34) ${ass.take(5)}-${ass.drop(5)}", null, 2, null)
                1 -> NumeroContato("${ass.take(5)}-${ass.drop(5)}", "+5534$ass", 2, null)
                else -> NumeroContato("015 34 $ass", "+5534$ass", 2, null)
            }
            todosContatos += ContatoCelular(i.toLong(), "k-limpo-$i", "Unico $i", listOf(numero))
        }
        // Par garantido de conflito de número entre dois contatos de nomes diferentes (um com DDD, outro sem DDD).
        conversasBase += conversa("wa:conflito-fixo", "+55 34 99200-0010", "c-10")
        todosContatos += contato("k-conf-a", "Conflito A", "(34) 99200-0010")
        todosContatos += contato("k-conf-b", "Conflito B", "99200-0010")
        fun numeroMisto(): NumeroContato {
            val ass = assinantesMistos[random.nextInt(assinantesMistos.size)]
            val ddd = ddds[random.nextInt(ddds.size)]
            val dddNorm = ddds[random.nextInt(ddds.size)]
            val texto = when (random.nextInt(6)) {
                0 -> "($ddd) $ass"
                1 -> "+55 $ddd $ass"
                2 -> ass
                3 -> "015 $ddd $ass"
                4 -> "+1 415 ${ass.takeLast(7)}"
                else -> ass.takeLast(5)
            }
            val norm = when (random.nextInt(3)) {
                0 -> "+55$dddNorm$ass"
                1 -> "+1415${ass.takeLast(7)}"
                else -> null
            }
            return NumeroContato(texto, norm, 2, null)
        }
        for (i in 0 until 120) {
            val nome = if (i % 9 == 0) "Repetido ${i % 4}" else "Misto $i"
            todosContatos += ContatoCelular((100 + i).toLong(), "k-misto-$i", nome, List(1 + random.nextInt(2)) { numeroMisto() })
        }

        val resultado = reconhecerContatos(todosContatos, clientesBase, conversasBase, truncado = false)

        val clientesPorId = clientesBase.associateBy { it.id }
        val conversasReaisPorCliente = conversasBase
            .filter { !isContactPreBlock(it) }
            .groupingBy { it.clientId }
            .eachCount()
        val reaisComTelefone = conversasBase
            .filter { !isContactPreBlock(it) }
            .mapNotNull { c -> telefonesComDddDaConversa(c.displayLabel).firstOrNull()?.let { c to it } }
        var achados = 0
        var bloqueadosPorConflito = 0
        for ((i, contato) in todosContatos.withIndex()) {
            val jaECliente = clientesBase.any { cli ->
                cli.phone.isNotBlank() && contato.numeros.any { mesmoTelefone(it, NumeroContato(cli.phone, null, 0, null)) }
            }
            if (jaECliente) continue
            val chaveNome = contactNameKey(contato.nome)
            val temConversaDoNome = isMatchableLabel(contato.nome) &&
                conversasBase.any { !isContactPreBlock(it) && isMatchableLabel(it.displayLabel) && contactNameKey(it.displayLabel) == chaveNome }
            if (temConversaDoNome) continue

            val grupo = todosContatos.filter { contactNameKey(it.nome) == chaveNome }
            val repetido = !saoMesmaPessoa(grupo)
            val casadas = reaisComTelefone.filter { (_, numConv) ->
                contato.numeros.any { mesmoTelefoneSemDuvidaDeDdd(it, numConv) }
            }
            val numerosCasados = contato.numeros.filter { n ->
                reaisComTelefone.any { (_, numConv) -> mesmoTelefoneSemDuvidaDeDdd(n, numConv) }
            }
            val donoBruto = if (casadas.isNotEmpty() && casadas.all { it.first.clientId != null }) {
                casadas.map { it.first.clientId }.toSet().singleOrNull()?.let { clientesPorId[it] }
            } else {
                null
            }
            val donoConfirmado = donoBruto?.takeIf { it.nameConfirmed && it.phone.isBlank() && !it.ehProvisorioDoRobo() }
            val donoProvisorio = donoBruto?.takeIf {
                it.ehProvisorioDoRobo() &&
                    conversasReaisPorCliente[it.id] == 1 &&
                    (it.phone.isBlank() || grupo.all { c -> c.numeros.any { n -> mesmoTelefone(n, NumeroContato(it.phone, null, 0, null)) } })
            }
            val dono = donoConfirmado ?: donoProvisorio
            val outroTemNumero = numerosCasados.any { n ->
                todosContatos.any { outro ->
                    contactNameKey(outro.nome) != chaveNome && outro.numeros.any { mesmoTelefone(n, it) }
                }
            }
            val menorConversaId = casadas.minOfOrNull { it.first.conversationId }
            val esperado = when {
                repetido || dono == null || outroTemNumero -> Reconhecimento.Livre
                donoProvisorio != null -> Reconhecimento.JaConversou(menorConversaId!!)
                else -> Reconhecimento.JaEClientePeloWhatsApp(dono.id)
            }
            assertEquals("contato $i ${contato.nome} ${contato.numeros}", esperado, resultado[i].reconhecimento)
            val esperadoConversaId = if (esperado is Reconhecimento.Livre) null else menorConversaId
            assertEquals("conversaId contato $i", esperadoConversaId, resultado[i].conversaId)
            val esperadoProvisorioId = if (esperado is Reconhecimento.JaConversou) donoProvisorio?.id else null
            assertEquals("provisorioId contato $i", esperadoProvisorioId, resultado[i].provisorioId)
            val esperadoNumeroDoRotulo = if (esperado is Reconhecimento.JaEClientePeloWhatsApp) {
                val distintos = ArrayList<NumeroContato>()
                for (n in numerosCasados) juntarNumero(distintos, n)
                distintos.singleOrNull()?.takeIf { unico ->
                    contato.numeros.none { outro ->
                        !mesmoTelefone(outro, unico) && reaisComTelefone.any { (_, numConv) -> mesmoTelefone(outro, numConv) }
                    }
                }
            } else {
                null
            }
            assertEquals("numeroDoRotulo contato $i", esperadoNumeroDoRotulo, resultado[i].numeroDoRotulo)
            if (esperado is Reconhecimento.JaEClientePeloWhatsApp) achados++
            if (!repetido && dono != null && outroTemNumero) bloqueadosPorConflito++
        }
        assertTrue("achados=$achados", achados >= 10)
        assertTrue("bloqueadosPorConflito=$bloqueadosPorConflito", bloqueadosPorConflito >= 1)
    }

    @Test
    fun `provisional client by phone-label chat appears as ja conversou with same guards and counts`() {
        val prov = cliente("c-heitor", "Cliente WhatsApp", "", source = "whatsapp", confirmado = false)
        val outroProv = cliente("c-outro", "Cliente WhatsApp", "", source = "whatsapp", confirmado = false)
        val chat = conversa("wa:heitor", "+55 34 99610-3344", "c-heitor")
        val heitor = contato("k-heitor", "Heitor Vizinho", "(34) 99610-3344")

        val achado = reconhecer(heitor, clientes = listOf(prov), conversas = listOf(chat))
        assertEquals(Reconhecimento.JaConversou("wa:heitor"), achado.single().reconhecimento)
        assertEquals("wa:heitor", achado.single().conversaId)
        assertEquals("c-heitor", achado.single().provisorioId)
        assertNull(achado.single().numeroDoRotulo)
        assertEquals(ContatosContagens(todos = 1, jaConversaram = 1, escolhidos = 0), contagensContatos(achado, "", emptySet()))
        assertEquals(1, buscarContatos(achado, "heitor").size)
        assertEquals(1, buscarContatos(achado, "996103344").size)

        // Provisório já com o mesmo telefone continua JaConversou (D3), não JaECliente.
        val comMesmoTelefone = reconhecer(
            heitor,
            clientes = listOf(prov.copy(phone = "(34) 99610-3344")),
            conversas = listOf(chat),
        ).single()
        assertEquals(Reconhecimento.JaConversou("wa:heitor"), comMesmoTelefone.reconhecimento)
        assertEquals("wa:heitor", comMesmoTelefone.conversaId)
        assertEquals("c-heitor", comMesmoTelefone.provisorioId)

        // Provisório com outro telefone, ou com duas conversas reais: fica Livre.
        val comOutroTelefone = reconhecer(
            heitor,
            clientes = listOf(prov.copy(phone = "(34) 98888-7777")),
            conversas = listOf(chat),
        ).single()
        assertEquals(Reconhecimento.Livre, comOutroTelefone.reconhecimento)
        assertNull(comOutroTelefone.conversaId)
        assertNull(comOutroTelefone.provisorioId)

        val comDuasConversas = reconhecer(
            heitor,
            clientes = listOf(prov),
            conversas = listOf(chat, conversa("wa:heitor-2", "Heitor Outro", "c-heitor")),
        ).single()
        assertEquals(Reconhecimento.Livre, comDuasConversas.reconhecimento)
        assertNull(comDuasConversas.conversaId)
        assertNull(comDuasConversas.provisorioId)

        // Mesmas travas de dúvida do 533d15ab: sem DDD, DDD diferente, dois clientes, conversa sem cliente, outro contato, nome repetido.
        val casosLivres = listOf(
            reconhecer(contato("k-sem-ddd", "Heitor", "99610-3344"), clientes = listOf(prov), conversas = listOf(chat)).single(),
            reconhecer(heitor, clientes = listOf(prov), conversas = listOf(conversa("wa:h2", "99610-3344", "c-heitor"))).single(),
            reconhecer(contato("k-sp", "Heitor", "(11) 99610-3344"), clientes = listOf(prov), conversas = listOf(chat)).single(),
            reconhecer(heitor, clientes = listOf(prov, outroProv), conversas = listOf(chat, conversa("wa:outro", "(34) 99610-3344", "c-outro"))).single(),
            reconhecer(heitor, clientes = listOf(prov), conversas = listOf(chat, conversa("wa:solta", "+55 34 99610-3344", null))).single(),
            reconhecer(heitor, contato("k-trab", "Heitor Trabalho", "(34) 99610-3344"), clientes = listOf(prov), conversas = listOf(chat))[0],
            reconhecer(heitor, contato("k-casa", "Heitor Casa", "99610-3344"), clientes = listOf(prov), conversas = listOf(chat))[0],
            reconhecer(contato("k-r1", "Heitor", "(34) 99610-3344"), contato("k-r2", "Heitor", "(34) 99000-1122"), clientes = listOf(prov), conversas = listOf(chat))[0],
        )
        for (item in casosLivres) {
            assertEquals(Reconhecimento.Livre, item.reconhecimento)
            assertNull(item.conversaId)
            assertNull(item.provisorioId)
        }

        // Duplicata da mesma pessoa (mesmo nome e mesmo número único) continua casando.
        val duplicata = reconhecer(
            contato("k-d1", "Heitor Vizinho", "(34) 99610-3344"),
            contato("k-d2", "Heitor Vizinho", "+55 34 99610-3344"),
            clientes = listOf(prov),
            conversas = listOf(chat),
        )
        assertTrue(duplicata.all {
            it.reconhecimento == Reconhecimento.JaConversou("wa:heitor") &&
                it.conversaId == "wa:heitor" &&
                it.provisorioId == "c-heitor"
        })

        // Contato com 2 números onde um já é de outro cliente confirmado não vaza a conversa do provisório para JaECliente.
        val confirmadoOutro = cliente("c-andre", "André Souza", "(34) 99811-2020")
        val misto = reconhecer(
            contato("k-misto", "Heitor Vizinho", "(34) 99811-2020", "(34) 99610-3344"),
            clientes = listOf(confirmadoOutro, prov),
            conversas = listOf(chat),
        ).single()
        assertEquals(Reconhecimento.JaECliente("c-andre"), misto.reconhecimento)
        assertNull(misto.conversaId)
        assertNull(misto.provisorioId)
    }

    @Test
    fun `provisional client by phone-label chat exposes marker and ignores marker-only`() {
        val prov = cliente("c-heitor", "Cliente WhatsApp", "", source = "whatsapp", confirmado = false)
        val chat = conversa("wa:heitor", "+55 34 99610-3344", "c-heitor")
        val heitor = contato("k-heitor", "Heitor Vizinho", "(34) 99610-3344")

        val marcadorContato = conversa(preBlockId("k-heitor"), "Heitor Vizinho", clientId = null, visto = 0, bloqueada = true)
        val comMarcadorContato = reconhecer(heitor, clientes = listOf(prov), conversas = listOf(chat, marcadorContato)).single()
        assertEquals(Reconhecimento.JaConversou("wa:heitor"), comMarcadorContato.reconhecimento)
        assertEquals("wa:heitor", comMarcadorContato.conversaId)
        assertEquals("c-heitor", comMarcadorContato.provisorioId)
        assertEquals(preBlockId("k-heitor"), comMarcadorContato.marcadorId)

        // Marcador ligado ao cliente provisório não conta como 2ª conversa real e aparece em marcadorId.
        val marcadorCliente = conversa(preBlockId("cliente:c-heitor"), "Cliente WhatsApp", clientId = "c-heitor", visto = 0, bloqueada = true)
        val comMarcadorCliente = reconhecer(heitor, clientes = listOf(prov), conversas = listOf(chat, marcadorCliente)).single()
        assertEquals(Reconhecimento.JaConversou("wa:heitor"), comMarcadorCliente.reconhecimento)
        assertEquals("wa:heitor", comMarcadorCliente.conversaId)
        assertEquals("c-heitor", comMarcadorCliente.provisorioId)
        assertEquals(preBlockId("cliente:c-heitor"), comMarcadorCliente.marcadorId)

        // Só o marcador (sem conversa real) continua Livre.
        val soMarcador = reconhecer(
            heitor,
            clientes = listOf(prov),
            conversas = listOf(conversa("wa:m-only", "+55 34 99610-3344", clientId = "c-heitor", visto = 0, bloqueada = true)),
        ).single()
        assertEquals(Reconhecimento.Livre, soMarcador.reconhecimento)
        assertNull(soMarcador.conversaId)
        assertNull(soMarcador.provisorioId)
    }

    @Test
    fun `two-number contact keeps numeroDoRotulo only when phone-label match is unique`() {
        val ana = cliente("c-ana", "Ana Souza", "", source = "whatsapp", confirmado = true)
        val chatAna = conversa("wa:ana", "+55 34 99610-3344", "c-ana")

        // Fixo primeiro, celular depois (e ordem inversa): prova única aponta o celular que casou com o rótulo.
        val fixoPrimeiro = reconhecer(
            contato("k-bruno", "Bruno", "(34) 3232-1100", "(34) 99610-3344"),
            clientes = listOf(ana),
            conversas = listOf(chatAna),
        ).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-ana"), fixoPrimeiro.reconhecimento)
        assertTrue(fixoPrimeiro.doisNumeros)
        assertEquals("wa:ana", fixoPrimeiro.conversaId)
        assertEquals("(34) 99610-3344", fixoPrimeiro.numeroDoRotulo?.numero)

        val celularPrimeiro = reconhecer(
            contato("k-bruno2", "Bruno", "(34) 99610-3344", "(34) 3232-1100"),
            clientes = listOf(ana),
            conversas = listOf(chatAna),
        ).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-ana"), celularPrimeiro.reconhecimento)
        assertEquals("(34) 99610-3344", celularPrimeiro.numeroDoRotulo?.numero)

        // Dois números distintos casando com rótulos do mesmo cliente: sem prova única -> numeroDoRotulo nulo.
        val ambosCasam = reconhecer(
            contato("k-bruno3", "Bruno", "(34) 3232-1100", "(34) 99610-3344"),
            clientes = listOf(ana),
            conversas = listOf(chatAna, conversa("wa:ana-fixo", "+55 34 3232-1100", "c-ana")),
        ).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-ana"), ambosCasam.reconhecimento)
        assertNull(ambosCasam.numeroDoRotulo)

        // Segundo número sem DDD também bate com uma conversa real: prova deixa de ser única.
        val segundoSemDddBate = reconhecer(
            contato("k-bruno4", "Bruno", "(34) 99610-3344", "3232-1100"),
            clientes = listOf(ana),
            conversas = listOf(chatAna, conversa("wa:outro-fixo", "+55 34 3232-1100", null)),
        ).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-ana"), segundoSemDddBate.reconhecimento)
        assertNull(segundoSemDddBate.numeroDoRotulo)

        // Contato com 2 números casado PELO NOME: não tem numeroDoRotulo.
        val peloNome = reconhecer(
            contato("k-gustavo", "Gustavo Reis", "(34) 3232-1100", "(34) 99610-3344"),
        ).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-gustavo"), peloNome.reconhecimento)
        assertNull(peloNome.numeroDoRotulo)
    }

    @Test
    fun `truncated agenda drops phone-label match while keeping name and registered-phone matches`() {
        val clientePorRotulo = cliente("c-silvio", "Sílvio", "", source = "whatsapp")
        val provisorioPorRotulo = cliente("c-davi", "Cliente WhatsApp", "", source = "whatsapp", confirmado = false)
        val clientePorNome = cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp")
        val provisorioPorNome = cliente("c-igor", "Cliente WhatsApp", "", source = "whatsapp", confirmado = false)
        val clientePorTelefone = cliente("c-andre", "André Souza", "(34) 99811-2020")

        val contatosEntrada = listOf(
            contato("k-silvio", "Sílvio Vizinho", "(34) 99610-3344"),
            contato("k-davi", "Davi Oficina", "(34) 99720-5566"),
            contato("k-gustavo", "Gustavo Reis", "(34) 99402-1177"),
            contato("k-igor", "Igor Padaria", "(34) 99515-7788"),
            contato("k-andre", "Dedé", "(34) 99811-2020"),
        )
        val clientesEntrada = listOf(clientePorRotulo, provisorioPorRotulo, clientePorNome, provisorioPorNome, clientePorTelefone)
        val conversasEntrada = listOf(
            conversa("wa:silvio", "+55 34 99610-3344", "c-silvio"),
            conversa("wa:davi", "+55 34 99720-5566", "c-davi"),
            conversa("wa:gustavo", "Gustavo Reis", "c-gustavo"),
            conversa("wa:igor", "Igor Padaria", "c-igor"),
        )

        // Controle com agenda inteira: ambos os rótulos de telefone são reconhecidos.
        val inteira = reconhecerContatos(contatosEntrada, clientesEntrada, conversasEntrada, truncado = false).associateBy { it.chave }
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-silvio"), inteira.getValue("k-silvio").reconhecimento)
        assertEquals("wa:silvio", inteira.getValue("k-silvio").conversaId)
        assertEquals("(34) 99610-3344", inteira.getValue("k-silvio").numeroDoRotulo?.numero)
        assertEquals(Reconhecimento.JaConversou("wa:davi"), inteira.getValue("k-davi").reconhecimento)
        assertEquals("wa:davi", inteira.getValue("k-davi").conversaId)
        assertEquals("c-davi", inteira.getValue("k-davi").provisorioId)

        // Com agenda cortada: só a prova pelo rótulo de telefone deixa de valer; nome e telefone cadastrado continuam iguais.
        val cortada = reconhecerContatos(contatosEntrada, clientesEntrada, conversasEntrada, truncado = true).associateBy { it.chave }
        assertEquals(Reconhecimento.Livre, cortada.getValue("k-silvio").reconhecimento)
        assertNull(cortada.getValue("k-silvio").conversaId)
        assertNull(cortada.getValue("k-silvio").numeroDoRotulo)
        assertEquals(Reconhecimento.Livre, cortada.getValue("k-davi").reconhecimento)
        assertNull(cortada.getValue("k-davi").conversaId)
        assertNull(cortada.getValue("k-davi").provisorioId)

        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-gustavo"), cortada.getValue("k-gustavo").reconhecimento)
        assertEquals("wa:gustavo", cortada.getValue("k-gustavo").conversaId)
        assertEquals(Reconhecimento.JaConversou("wa:igor"), cortada.getValue("k-igor").reconhecimento)
        assertEquals("wa:igor", cortada.getValue("k-igor").conversaId)
        assertEquals("c-igor", cortada.getValue("k-igor").provisorioId)
        assertEquals(Reconhecimento.JaECliente("c-andre"), cortada.getValue("k-andre").reconhecimento)
    }
}
