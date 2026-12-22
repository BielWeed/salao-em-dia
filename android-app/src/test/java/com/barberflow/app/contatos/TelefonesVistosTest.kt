package com.barberflow.app.contatos

import android.provider.ContactsContract.CommonDataKinds.Phone
import com.barberflow.app.barbearia.phonesMatchForComparison
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TelefonesVistos] responde o mesmo que varrer a lista inteira com [mesmoTelefone] (o jeito de antes, que gastava tempo ao
 * quadrado com o número de contatos marcados). Telefones inventados.
 */
class TelefonesVistosTest {
    private fun num(texto: String, normalizado: String? = null) = NumeroContato(texto, normalizado, Phone.TYPE_MOBILE, null)

    private fun varrendo(lista: List<NumeroContato>, numero: NumeroContato) = lista.any { mesmoTelefone(it, numero) }

    @Test
    fun `the same phone written two ways is seen (H8), a different phone is not`() {
        val vistos = TelefonesVistos()
        vistos.adicionar(num("015 34 99123-4567", "+5534991234567"))

        assertTrue(vistos.contem(num("(34) 99123-4567")))
        assertTrue("só o número internacional bate", vistos.contem(num("telefone sem forma útil", "+5534991234567")))
        assertTrue("sem o DDD, pelo final", vistos.contem(num("99123-4567")))
        assertFalse(vistos.contem(num("(34) 99123-4568")))
        assertFalse("um contato sem número que sirva nunca é 'visto'", vistos.contem(num("sem número")))
    }

    @Test
    fun `the phone is seen from any of its forms, in both directions of the optional area code`() {
        // Guardado COM o DDD: o outro, sem DDD, é o mesmo; guardado SEM o DDD: o outro, com DDD, também.
        val comDdd = TelefonesVistos().apply { adicionar(num("(34) 99123-4567")) }
        val semDdd = TelefonesVistos().apply { adicionar(num("99123-4567")) }

        assertTrue(comDdd.contem(num("99123-4567")))
        assertTrue(semDdd.contem(num("(34) 99123-4567")))
        // O 9º dígito de um celular de 8 dígitos e o +55 também não separam ninguém.
        assertTrue(comDdd.contem(num("(34) 9123-4567")))
        assertTrue(comDdd.contem(num("+55 34 99123-4567")))
        // Código de operadora (0 + 2 dígitos) e 0055 já batem sozinhos; "+55 015 ..." ainda depende do normalizado (H8).
        assertTrue(comDdd.contem(num("015 34 99123-4567")))
        assertTrue(comDdd.contem(num("0055 34 99123-4567")))
        assertFalse(comDdd.contem(num("+55 015 34 99123-4567")))
        assertTrue(comDdd.contem(num("+55 015 34 99123-4567", "+5534991234567")))
    }

    @Test
    fun `a foreign number only matches the same foreign number`() {
        val vistos = TelefonesVistos().apply { adicionar(num("+1 415 555 0101")) }

        assertTrue(vistos.contem(num("+1 (415) 555-0101")))
        assertFalse("o final igual de um número do Brasil não é o mesmo telefone", vistos.contem(num("(34) 415-550101")))
        assertFalse(vistos.contem(num("+1 415 555 0102")))
        val brasil = TelefonesVistos().apply { adicionar(num("(34) 99123-4567")) }
        assertFalse(brasil.contem(num("+351 34 99123-4567")))
    }

    @Test
    fun `an empty set sees nothing and adding a number with no usable form changes nothing`() {
        val vistos = TelefonesVistos()
        assertFalse(vistos.contem(num("(34) 99123-4567")))
        vistos.adicionar(num("sem número"))
        vistos.adicionar(num("+55 99123-4567"))
        assertFalse(vistos.contem(num("(34) 99123-4567")))
        assertFalse(vistos.contem(num("99123-4567")))
    }

    @Test
    fun `different area codes via normalized number never match while same area code, single-side missing area code, foreign and extension work`() {
        val semDddNorm34 = num("99877-1203", "+5534998771203")
        val comDdd11 = num("(11) 99877-1203")
        val comDdd34 = num("(34) 99877-1203")
        val semDdd = num("99877-1203")
        val mistoEstrangeiro = num("99877-1203", "+14155550101")

        val vistosNorm34 = TelefonesVistos().apply { adicionar(semDddNorm34) }
        assertFalse(vistosNorm34.contem(comDdd11))
        assertTrue(vistosNorm34.contem(comDdd34))
        assertTrue(vistosNorm34.contem(semDdd))

        val vistosDdd11 = TelefonesVistos().apply { adicionar(comDdd11) }
        assertFalse(vistosDdd11.contem(semDddNorm34))
        assertTrue(vistosDdd11.contem(semDdd))

        val vistosSemDdd = TelefonesVistos().apply { adicionar(semDdd) }
        assertTrue(vistosSemDdd.contem(semDddNorm34))
        assertTrue(vistosSemDdd.contem(comDdd11))
        assertTrue(vistosSemDdd.contem(mistoEstrangeiro))

        val vistosMisto = TelefonesVistos().apply { adicionar(mistoEstrangeiro) }
        assertFalse(vistosMisto.contem(comDdd11))
        assertTrue(vistosMisto.contem(semDdd))
        assertTrue(vistosMisto.contem(num("+1 (415) 555-0101")))

        // Estrangeiro curto (< 10 dígitos) continua casando só com o mesmo estrangeiro.
        val estrangeiroCurto = TelefonesVistos().apply { adicionar(num("+298 123456")) }
        assertTrue(estrangeiroCurto.contem(num("+298123456")))
        assertFalse(estrangeiroCurto.contem(num("(34) 2981-2345")))

        // Ramal após vírgula ou ponto e vírgula é ignorado na comparação.
        val vistosRamal = TelefonesVistos().apply { adicionar(num("011 3245-6789,12")) }
        assertTrue(vistosRamal.contem(num("(11) 3245-6789")))
        assertTrue(vistosRamal.contem(num("011 3245-6789;34")))
        assertFalse(vistosRamal.contem(num("(34) 3245-6789")))
    }

    /**
     * O limite que importa: o mesmo resultado da varredura, em muitas combinações de escrita (máscara, +55, 015, 9º dígito, sem
     * DDD, número normalizado de outro DDD, ramal após `,`/`;`, número internacional, +55 sem DDD, texto sem dígito), guardando e
     * perguntando por números ao acaso.
     */
    @Test
    fun `it answers exactly what scanning the whole list with the phone comparison answers`() {
        val sorteio = Random(20261221L)
        val assinantes = listOf("99123-4567", "99402-1177", "3232-1100", "9123-4567", "98877-6655", "3214-5566")
        val ddds = listOf("34", "11", "21", "55", "43")

        fun escrever(): NumeroContato {
            val ass = assinantes[sorteio.nextInt(assinantes.size)]
            val ddd = ddds[sorteio.nextInt(ddds.size)]
            val dddNorm = ddds[sorteio.nextInt(ddds.size)]
            val soAssinante = ass.replace("-", "")
            val texto = when (sorteio.nextInt(15)) {
                0 -> "($ddd) $ass"
                1 -> "$ddd $soAssinante"
                2 -> "+55$ddd$soAssinante"
                3 -> "+55 $ddd $ass"
                4 -> "015 $ddd $ass"
                5 -> "+55 015 $ddd $ass"
                6 -> ass
                7 -> soAssinante
                8 -> "+55 $ass"
                9 -> "+1 415 ${soAssinante.take(3)} ${soAssinante.drop(3)}"
                10 -> "+351 $ddd $soAssinante"
                11 -> "0$ddd$soAssinante"
                12 -> "0$ddd $ass,12"
                13 -> "($ddd) $ass;34"
                else -> "ramal ${sorteio.nextInt(100)}"
            }
            val normalizado = when (sorteio.nextInt(4)) {
                0 -> "+55$dddNorm$soAssinante"
                1 -> "+1415${soAssinante.take(7)}"
                2 -> "sem +"
                else -> null
            }
            return num(texto, normalizado)
        }

        fun bateriaSemFiltroDeDdd(a: NumeroContato, b: NumeroContato): Boolean =
            a.formasParaComparar().any { fa -> b.formasParaComparar().any { fb -> phonesMatchForComparison(fa, fb) } }

        var iguais = 0
        var diferentes = 0
        var conflitosDddPorNormalizado = 0
        repeat(400) {
            val guardados = List(1 + sorteio.nextInt(12)) { escrever() }
            val vistos = TelefonesVistos()
            guardados.forEach { vistos.adicionar(it) }
            repeat(40) {
                val pergunta = escrever()
                val esperado = varrendo(guardados, pergunta)
                assertEquals("guardados=$guardados pergunta=$pergunta", esperado, vistos.contem(pergunta))
                if (esperado) {
                    iguais++
                } else {
                    diferentes++
                    if (guardados.any { bateriaSemFiltroDeDdd(it, pergunta) }) conflitosDddPorNormalizado++
                }
            }
        }
        // O teste não é vazio: acha coincidência, diferença e conflitos de DDD via normalizado em quantidade.
        assertTrue("coincidências: $iguais", iguais > 1_000)
        assertTrue("diferenças: $diferentes", diferentes > 1_000)
        assertTrue("conflitos de DDD via normalizado: $conflitosDddPorNormalizado", conflitosDddPorNormalizado > 50)
    }

    @Test
    fun `ten thousand marked numbers are checked in linear time, not squared`() {
        val numeros = List(10_000) { i ->
            val s = (90_000_000 + i).toString()
            num("(34) ${s.substring(0, 5)}-${s.substring(5)}")
        }
        val vistos = TelefonesVistos()
        val inicio = System.nanoTime()
        for (n in numeros) {
            assertFalse(vistos.contem(n))
            vistos.adicionar(n)
        }
        for (n in numeros) assertTrue(vistos.contem(n))
        val ms = (System.nanoTime() - inicio) / 1_000_000
        println("TelefonesVistos 10.000 numeros: $ms ms")
        // A varredura de antes fazia ~50 milhões de comparações aqui (dezenas de segundos); a busca por final faz 20 mil.
        assertTrue("levou $ms ms", ms < 5_000)
    }
}
