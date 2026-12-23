package com.barberflow.app.contatos

import org.junit.Assert.assertEquals
import org.junit.Test

/** Os textos do resultado (10) e do desfazer (10b): singular e plural certos, que é onde texto montado em código costuma errar. */
class ContatosTextosImportacaoTest {
    private fun efeito(
        saem: List<String> = emptyList(),
        desbloqueados: List<String> = emptyList(),
        continuam: List<String> = emptyList(),
        ficam: List<String> = emptyList(),
        seguem: List<String> = emptyList(),
        deixam: List<String> = emptyList(),
        deixamComHorario: List<String> = emptyList(),
        parciais: List<String> = emptyList(),
    ) = EfeitoDesfazer(saem, desbloqueados, continuam, ficam, seguem, deixam, deixamComHorario, parciais)

    @Test
    fun `undo tells who stops being a client and keeps the conversation`() {
        val efeito = efeito(saem = listOf("Carlos"), deixam = listOf("João"))
        assertEquals("Saem 2 clientes. Carlos sai de Clientes. João deixa de ser cliente, mas a conversa continua.", ContatosTextos.desfazerTexto(efeito))
        assertEquals("Carlos saiu de Clientes. João deixou de ser cliente, mas a conversa continua.", ContatosTextos.desfeitoTexto(efeito))
    }

    @Test
    fun `undo tells when a confirmed provisional client also keeps a new appointment`() {
        val singular = efeito(deixamComHorario = listOf("João"))
        assertEquals(
            "Sai 1 cliente. João deixa de ser cliente, mas a conversa e o horário continuam.",
            ContatosTextos.desfazerTexto(singular),
        )
        assertEquals(
            "João deixou de ser cliente, mas a conversa e o horário continuam.",
            ContatosTextos.desfeitoTexto(singular),
        )

        val plural = efeito(saem = listOf("Carlos"), deixamComHorario = listOf("João", "Pedro"))
        assertEquals(
            "Saem 3 clientes. Carlos sai de Clientes. João e Pedro deixam de ser cliente, mas a conversa e o horário continuam.",
            ContatosTextos.desfazerTexto(plural),
        )
        assertEquals(
            "Carlos saiu de Clientes. João e Pedro deixaram de ser cliente, mas a conversa e o horário continuam.",
            ContatosTextos.desfeitoTexto(plural),
        )
    }

    @Test
    fun `linked conversation from another contact names who wrote on WhatsApp`() {
        assertEquals(
            "Conversa ligada. No WhatsApp aparece como João.",
            ContatosTextos.conversaLigadaDeOutro("João"),
        )
    }

    @Test
    fun `the receipt of the design`() {
        assertEquals("2 clientes novos, 1 telefone completado e 2 bloqueados.", ContatosTextos.resumoImportacao(2, 1, 2))
    }

    @Test
    fun `the receipt in the singular`() {
        assertEquals("1 cliente novo, 1 telefone completado e 1 bloqueado.", ContatosTextos.resumoImportacao(1, 1, 1))
    }

    @Test
    fun `the receipt with two parts, one part and none`() {
        assertEquals("2 clientes novos e 1 bloqueado.", ContatosTextos.resumoImportacao(2, 0, 1))
        assertEquals("1 telefone completado e 3 bloqueados.", ContatosTextos.resumoImportacao(0, 1, 3))
        assertEquals("3 bloqueados.", ContatosTextos.resumoImportacao(0, 0, 3))
        assertEquals("1 telefone completado.", ContatosTextos.resumoImportacao(0, 1, 0))
        assertEquals("300 clientes novos.", ContatosTextos.resumoImportacao(300, 0, 0))
        assertEquals("Nada foi guardado.", ContatosTextos.resumoImportacao(0, 0, 0))
    }

    @Test
    fun `contacts left out`() {
        assertEquals("1 contato ficou de fora.", ContatosTextos.deixouDeFora(1))
        assertEquals("2 contatos ficaram de fora.", ContatosTextos.deixouDeFora(2))
    }

    @Test
    fun `the question of the design`() {
        val texto = ContatosTextos.desfazerTexto(
            efeito(
                saem = listOf("Carlos Mendes", "Diego Costa"),
                desbloqueados = listOf("Distribuidora Gelo", "Mãe"),
                continuam = listOf("Gustavo Reis"),
            ),
        )
        assertEquals(
            "Saem 2 clientes e 2 contatos são desbloqueados. Carlos Mendes e Diego Costa saem de Clientes. " +
                "Distribuidora Gelo e Mãe voltam a receber resposta do robô. " +
                "Quem já tem horário ou conversa fica: Gustavo Reis continua cliente e só perde o telefone trazido.",
            texto,
        )
    }

    @Test
    fun `the question in the singular`() {
        assertEquals(
            "Sai 1 cliente e 1 contato é desbloqueado. Carlos Mendes sai de Clientes. Mãe volta a receber resposta do robô.",
            ContatosTextos.desfazerTexto(efeito(saem = listOf("Carlos Mendes"), desbloqueados = listOf("Mãe"))),
        )
    }

    @Test
    fun `the question with only one kind of change`() {
        assertEquals(
            "Saem 2 clientes. Carlos Mendes e Diego Costa saem de Clientes.",
            ContatosTextos.desfazerTexto(efeito(saem = listOf("Carlos Mendes", "Diego Costa"))),
        )
        assertEquals(
            "1 contato é desbloqueado. Mãe volta a receber resposta do robô.",
            ContatosTextos.desfazerTexto(efeito(desbloqueados = listOf("Mãe"))),
        )
    }

    @Test
    fun `the question when nobody leaves`() {
        assertEquals(
            "Ninguém sai nem é desbloqueado. Quem já tem horário ou conversa fica: Gustavo Reis e Paulo Freitas continuam clientes e só perdem o telefone trazido.",
            ContatosTextos.desfazerTexto(efeito(continuam = listOf("Gustavo Reis", "Paulo Freitas"))),
        )
    }

    @Test
    fun `the question says who stays as is`() {
        assertEquals(
            "Sai 1 cliente. Carlos Mendes sai de Clientes. Fica como está: Diego Costa.",
            ContatosTextos.desfazerTexto(efeito(saem = listOf("Carlos Mendes"), ficam = listOf("Diego Costa"))),
        )
        assertEquals(
            "Ninguém sai nem é desbloqueado. Ficam como estão: Diego Costa e Paulo Freitas.",
            ContatosTextos.desfazerTexto(efeito(ficam = listOf("Diego Costa", "Paulo Freitas"))),
        )
    }

    @Test
    fun `a long list of names is cut after four`() {
        val nomes = (1..7).map { "Pessoa $it" }
        assertEquals(
            "Saem 7 clientes. Pessoa 1, Pessoa 2, Pessoa 3, Pessoa 4 e mais 3 saem de Clientes.",
            ContatosTextos.desfazerTexto(efeito(saem = nomes)),
        )
        assertEquals("A, B, C e D", ContatosTextos.listaDeNomes(listOf("A", "B", "C", "D")))
        assertEquals("A e B", ContatosTextos.listaDeNomes(listOf("A", "B")))
        assertEquals("A", ContatosTextos.listaDeNomes(listOf("A")))
    }

    @Test
    fun `what the screen says after the undo`() {
        assertEquals(
            "Carlos Mendes e Diego Costa saíram de Clientes. Distribuidora Gelo e Mãe voltam a receber resposta do robô. " +
                "Gustavo Reis continua cliente e só perdeu o telefone trazido.",
            ContatosTextos.desfeitoTexto(
                efeito(
                    saem = listOf("Carlos Mendes", "Diego Costa"),
                    desbloqueados = listOf("Distribuidora Gelo", "Mãe"),
                    continuam = listOf("Gustavo Reis"),
                ),
            ),
        )
        assertEquals(
            "Carlos Mendes saiu de Clientes. Mãe volta a receber resposta do robô. Paulo Freitas e Rafael continuam clientes e só perderam o telefone trazido. " +
                "Diego Costa fica como está. Gelo continua bloqueado. Desbloqueie em Clientes.",
            ContatosTextos.desfeitoTexto(
                efeito(
                    saem = listOf("Carlos Mendes"),
                    desbloqueados = listOf("Mãe"),
                    continuam = listOf("Paulo Freitas", "Rafael"),
                    ficam = listOf("Diego Costa"),
                    seguem = listOf("Gelo"),
                ),
            ),
        )
        assertEquals("Nada para desfazer.", ContatosTextos.desfeitoTexto(efeito()))
    }

    @Test
    fun `blocked row detail warns in singular and plural and cuts long lists of names`() {
        assertEquals("Bloqueado", ContatosTextos.bloqueadoDetalhe(jaEstava = false))
        assertEquals("Já estava bloqueado", ContatosTextos.bloqueadoDetalhe(jaEstava = true))
        assertEquals(
            "Bloqueado. O número também está em João, que já escreveu. Se for a mesma pessoa, bloqueie a conversa dela em Clientes.",
            ContatosTextos.bloqueadoDetalhe(jaEstava = false, outrosQueEscreveram = listOf("João")),
        )
        assertEquals(
            "Bloqueado. O número também está em João e João Trabalho, que já escreveram. Se for a mesma pessoa, bloqueie as conversas dela em Clientes.",
            ContatosTextos.bloqueadoDetalhe(jaEstava = false, outrosQueEscreveram = listOf("João", "João Trabalho")),
        )
        assertEquals(
            "Bloqueado. O número também está em A, B, C, D e mais 1, que já escreveram. Se for a mesma pessoa, bloqueie as conversas dela em Clientes.",
            ContatosTextos.bloqueadoDetalhe(jaEstava = false, outrosQueEscreveram = listOf("A", "B", "C", "D", "E")),
        )
    }

    @Test
    fun `the question before undo also says who stays blocked in singular and plural`() {
        assertEquals(
            "Ninguém sai nem é desbloqueado. Gelo continua bloqueado. Desbloqueie em Clientes.",
            ContatosTextos.desfazerTexto(efeito(seguem = listOf("Gelo"))),
        )
        assertEquals(
            "Sai 1 cliente. Carlos Mendes sai de Clientes. Gelo e João continuam bloqueados. Desbloqueie em Clientes.",
            ContatosTextos.desfazerTexto(efeito(saem = listOf("Carlos Mendes"), seguem = listOf("Gelo", "João"))),
        )
    }

    @Test
    fun `partial unblock in singular and plural never says nobody is unblocked`() {
        val singular = efeito(parciais = listOf("João"))
        assertEquals(
            "1 contato é desbloqueado em parte. João volta a receber resposta em um dos números; o outro continua bloqueado. Desbloqueie em Clientes.",
            ContatosTextos.desfazerTexto(singular),
        )
        assertEquals(
            "João volta a receber resposta em um dos números; o outro continua bloqueado. Desbloqueie em Clientes.",
            ContatosTextos.desfeitoTexto(singular),
        )

        val plural = efeito(parciais = listOf("João", "Pedro"))
        assertEquals(
            "2 contatos são desbloqueados em parte. João e Pedro voltam a receber resposta em um dos números; os outros continuam bloqueados. Desbloqueie em Clientes.",
            ContatosTextos.desfazerTexto(plural),
        )
        assertEquals(
            "João e Pedro voltam a receber resposta em um dos números; os outros continuam bloqueados. Desbloqueie em Clientes.",
            ContatosTextos.desfeitoTexto(plural),
        )

        val comTodos = efeito(
            saem = listOf("Carlos Mendes"),
            desbloqueados = listOf("Mãe"),
            parciais = listOf("João"),
            seguem = listOf("Gelo"),
        )
        assertEquals(
            "Sai 1 cliente, 1 contato é desbloqueado e 1 em parte. Carlos Mendes sai de Clientes. Mãe volta a receber resposta do robô. " +
                "João volta a receber resposta em um dos números; o outro continua bloqueado. Gelo continua bloqueado. Desbloqueie em Clientes.",
            ContatosTextos.desfazerTexto(comTodos),
        )
        assertEquals(
            "Carlos Mendes saiu de Clientes. Mãe volta a receber resposta do robô. " +
                "João volta a receber resposta em um dos números; o outro continua bloqueado. Gelo continua bloqueado. Desbloqueie em Clientes.",
            ContatosTextos.desfeitoTexto(comTodos),
        )

        val clienteEParcial = efeito(saem = listOf("Carlos Mendes"), parciais = listOf("João", "Pedro"))
        assertEquals(
            "Sai 1 cliente e 2 contatos são desbloqueados em parte. Carlos Mendes sai de Clientes. " +
                "João e Pedro voltam a receber resposta em um dos números; os outros continuam bloqueados. Desbloqueie em Clientes.",
            ContatosTextos.desfazerTexto(clienteEParcial),
        )
    }

    @Test
    fun `texts name the client only when a different client name is given`() {
        assertEquals("Já é cliente (pelo WhatsApp)", ContatosTextos.jaEClientePeloWhatsApp())
        assertEquals("Já é cliente (pelo WhatsApp)", ContatosTextos.jaEClientePeloWhatsApp("   "))
        assertEquals("Já é cliente: Ana Souza", ContatosTextos.jaEClientePeloWhatsApp("Ana Souza"))

        assertEquals("Telefone completado no cliente", ContatosTextos.telefoneCompletado())
        assertEquals("Telefone completado no cliente", ContatosTextos.telefoneCompletado(""))
        assertEquals("Telefone completado no cliente Ana Souza", ContatosTextos.telefoneCompletado("Ana Souza"))

        assertEquals(
            "Tem dois números. Complete o telefone à mão.",
            ContatosTextos.motivoDoPulo(MotivoPulo.DOIS_NUMEROS),
        )
        assertEquals(
            "Tem dois números. Complete o telefone do cliente Ana Souza à mão.",
            ContatosTextos.motivoDoPulo(MotivoPulo.DOIS_NUMEROS, "Ana Souza"),
        )
        assertEquals(
            "Outro contato já completou o telefone deste cliente.",
            ContatosTextos.motivoDoPulo(MotivoPulo.MESMO_CLIENTE),
        )
        assertEquals(
            "Outro contato já completou o telefone do cliente Ana Souza.",
            ContatosTextos.motivoDoPulo(MotivoPulo.MESMO_CLIENTE, "Ana Souza"),
        )
        assertEquals(
            "O telefone não é aceito no cadastro de cliente.",
            ContatosTextos.motivoDoPulo(MotivoPulo.TELEFONE_INVALIDO),
        )
        assertEquals(
            "O telefone não é aceito no cadastro do cliente Ana Souza.",
            ContatosTextos.motivoDoPulo(MotivoPulo.TELEFONE_INVALIDO, "Ana Souza"),
        )
        assertEquals("Já é cliente.", ContatosTextos.motivoDoPulo(MotivoPulo.JA_E_CLIENTE))
        assertEquals("Já é cliente: Ana Souza.", ContatosTextos.motivoDoPulo(MotivoPulo.JA_E_CLIENTE, "Ana Souza"))
    }
}
