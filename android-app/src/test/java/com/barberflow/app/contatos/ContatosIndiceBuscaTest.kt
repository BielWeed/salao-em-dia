package com.barberflow.app.contatos

import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Equivalência entre [IndiceBuscaContatos] e [buscarContatos] / [contagensContatos] (inclui chaves repetidas e NBSP). */
class ContatosIndiceBuscaTest {
    private fun numero(texto: String, tipo: Int = 2) = NumeroContato(texto, null, tipo, null)

    private fun contato(chave: String, nome: String, vararg numeros: String) =
        ContatoCelular(chave.hashCode().toLong(), chave, nome, numeros.map { numero(it) })

    private fun reconhecer(
        vararg contatos: ContatoCelular,
        clientes: List<ClientEntity> = emptyList(),
        conversas: List<MessagingBindingEntity> = emptyList(),
    ) = reconhecerContatos(contatos.toList(), clientes, conversas, truncado = false)

    @Test
    fun `indice busca contatos matches buscarContatos across names, accents, NBSP, digits, masks and empty queries`() {
        val lista = reconhecer(
            contato("k-andre", "André\u00A0Souza", "(34) 99811-2020"),
            contato("k-joao", "João\u202FPaulo", "(34) 3232-1100", "(34) 99444-5566"),
            contato("k-maria", "Maria José", "+1 415 555-0143"),
            contato("k-alfa", "Box A1", "015 34 99123-4567"),
            contato("k-vazio", "Sem Telefone"),
            conversas = listOf(
                MessagingBindingEntity("wa:andre", "André Souza", null, paused = false, lastSeenAt = 1_000L),
            ),
        )
        val indice = IndiceBuscaContatos(lista)

        // Consulta vazia ou só com espaço/NBSP devolve a mesma instância da lista.
        assertSame(lista, indice.buscar(""))
        assertSame(lista, indice.buscar("   "))
        assertSame(lista, indice.buscar(" \u00A0\u202F "))

        val consultas = listOf(
            "andre",
            "ANDRÉ\u00A0SOUZA",
            "joao paulo",
            "joão\u00A0paulo",
            "99811",
            "+55 34 99811-2020",
            "3498112020",
            "99444",
            "34\u00A099444",
            "415 555",
            "001415555",
            "a1",
            "3232-1100",
            "sem telefone",
            "inexistente",
        )
        for (busca in consultas) {
            assertEquals("busca=[$busca]", buscarContatos(lista, busca), indice.buscar(busca))
        }
    }

    @Test
    fun `indice busca contatos matches buscarContatos with randomized inputs and duplicate keys`() {
        val random = Random(20261226)
        val nomesBase = listOf("André", "João", "José", "Mário", "Cláudio", "Luís", "Ana\u00A0Clara", "Box\u202FA2")
        val sobrenomes = listOf("Souza", "Silva", "Núñez", "Oliveira", "Prado", "Reis")
        val ddds = listOf("34", "11", "21")

        val contatos = (0 until 200).map { i ->
            // Força chaves duplicadas em parte da lista para garantir a mesma contagem de `lista.count { it.chave in escolhidos }`.
            val chave = if (i % 17 == 0) "dup-${i / 17}" else if ((i - 1) % 17 == 0 && i > 0) "dup-${(i - 1) / 17}" else "k-$i"
            val nome = "${nomesBase[random.nextInt(nomesBase.size)]} ${sobrenomes[random.nextInt(sobrenomes.size)]}"
            val qtdNumeros = random.nextInt(3)
            val numeros = List(qtdNumeros) {
                val ddd = ddds[random.nextInt(ddds.size)]
                val sub = "9%08d".format(random.nextInt(90_000_000) + 10_000_000)
                when (random.nextInt(4)) {
                    0 -> "($ddd) ${sub.take(5)}-${sub.drop(5)}"
                    1 -> "+55\u00A0$ddd\u00A0$sub"
                    2 -> "$ddd${sub.drop(1)}"
                    else -> "015 $ddd $sub"
                }
            }
            ContatoCelular(i.toLong(), chave, nome, numeros.map { numero(it) })
        }
        val conversas = (0 until 40).map { i ->
            val nome = contatos[i * 5].contato.nome
            MessagingBindingEntity("wa:c-$i", nome, null, paused = false, lastSeenAt = 1_000L + i)
        }
        val lista = reconhecerContatos(contatos, emptyList(), conversas, truncado = false)
        val indice = IndiceBuscaContatos(lista)
        val escolhidos = buildSet {
            add("dup-0")
            add("k-5")
            add("k-12")
            add("k-nao-existe")
        }

        val consultas = listOf(
            "", " \u00A0 ", "andre", "JOÃO", "nunez", "ana clara", "box a2",
            "34", "11", "+55 34", "99", "015", "a2", "zzz",
        ) + (0 until 16).map { random.nextInt(1000, 9999).toString() }

        for (busca in consultas) {
            val esperado = buscarContatos(lista, busca)
            val obtido = indice.buscar(busca)
            assertEquals("busca=[$busca]", esperado, obtido)

            val jaConversaram = obtido.filter { it.conversaId != null }
            val totalEscolhidos = if (escolhidos.isEmpty()) 0 else lista.count { it.chave in escolhidos }
            assertEquals(
                "contagens busca=[$busca]",
                contagensContatos(lista, busca, escolhidos),
                ContatosContagens(todos = obtido.size, jaConversaram = jaConversaram.size, escolhidos = totalEscolhidos),
            )
            val escolhidosFiltrados = if (escolhidos.isEmpty()) emptyList() else obtido.filter { it.chave in escolhidos }
            assertEquals(
                "escolhidos busca=[$busca]",
                buscarContatos(lista.filter { it.chave in escolhidos }, busca),
                escolhidosFiltrados,
            )
        }
        // Confere que o teste realmente exercitou chave duplicada.
        assertTrue(lista.count { it.chave == "dup-0" } >= 2)
    }

    @Test
    fun `indice busca contatos handles empty list`() {
        val vazia = emptyList<ContatoReconhecido>()
        val indice = IndiceBuscaContatos(vazia)
        assertSame(vazia, indice.buscar(""))
        assertTrue(indice.buscar("andre").isEmpty())
        assertEquals(buscarContatos(vazia, "3499811"), indice.buscar("3499811"))
    }
}
