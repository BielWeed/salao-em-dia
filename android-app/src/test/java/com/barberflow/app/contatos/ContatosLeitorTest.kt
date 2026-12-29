package com.barberflow.app.contatos

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * Um provedor de contatos de mentira: devolve só o que o teste mandou e anota como foi chamado.
 * Escrever (inserir, mudar, apagar) quebra o teste: o leitor é só de leitura.
 */
class ContatosProviderFalso : ContentProvider() {
    class Consulta(val uri: Uri, val projecao: List<String>, val selecao: String?, val naThreadPrincipal: Boolean)

    companion object {
        val consultas = CopyOnWriteArrayList<Consulta>()
        val escritas = AtomicInteger(0)

        @Volatile var linhas: List<Map<String, Any?>> = emptyList()
        @Volatile var aoConsultar: (() -> Cursor?)? = null

        fun zerar() {
            consultas.clear()
            escritas.set(0)
            linhas = emptyList()
            aoConsultar = null
        }
    }

    override fun onCreate(): Boolean = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val colunas = projection?.toList().orEmpty()
        consultas += Consulta(uri, colunas, selection, Looper.getMainLooper().thread === Thread.currentThread())
        aoConsultar?.let { return it() }
        val cursor = MatrixCursor(colunas.toTypedArray())
        for (linha in linhas) cursor.addRow(colunas.map { linha[it] }.toTypedArray())
        return cursor
    }

    override fun query(uri: Uri, projection: Array<out String>?, queryArgs: Bundle?, cancellationSignal: android.os.CancellationSignal?): Cursor? =
        query(uri, projection, null, null, null)

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? { escritas.incrementAndGet(); return null }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int { escritas.incrementAndGet(); return 0 }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int { escritas.incrementAndGet(); return 0 }
}

@RunWith(RobolectricTestRunner::class)
class ContatosLeitorTest {
    private val fonte: ContatosFonte
        get() = AndroidContatosFonte(ApplicationProvider.getApplicationContext<Context>().contentResolver)

    @Before
    fun preparar() {
        ContatosProviderFalso.zerar()
        Robolectric.setupContentProvider(ContatosProviderFalso::class.java, ContactsContract.AUTHORITY)
    }

    @After
    fun limpar() {
        ContatosProviderFalso.zerar()
    }

    private fun linha(
        id: Long,
        lookup: String?,
        nome: String?,
        numero: String?,
        normalizado: String? = null,
        tipo: Int = Phone.TYPE_MOBILE,
        rotulo: String? = null,
    ): Map<String, Any?> = mapOf(
        Phone.CONTACT_ID to id,
        Phone.LOOKUP_KEY to lookup,
        Phone.DISPLAY_NAME_PRIMARY to nome,
        Phone.NUMBER to numero,
        Phone.NORMALIZED_NUMBER to normalizado,
        Phone.TYPE to tipo,
        Phone.LABEL to rotulo,
    )

    private fun ler(): LeituraContatos = runBlocking { fonte.ler() }

    private fun lidos(): LeituraContatos.Lidos = ler() as LeituraContatos.Lidos

    @Test
    fun `groups numbers per contact and drops duplicates`() {
        ContatosProviderFalso.linhas = listOf(
            // As linhas chegam misturadas: o leitor agrupa pelo contato, não pela ordem.
            linha(1, "k-andre", "André Souza", "(34) 99811-2020", "+5534998112020"),
            linha(2, "k-carlos", "Carlos Mendes", "(34) 99321-4455", "+5534993214455"),
            linha(1, "k-andre", "André Souza", "+55 34 99811-2020", "+5534998112020"),
            linha(3, "k-paulo", "Paulo Freitas", "(34) 99876-1122", "+5534998761122", Phone.TYPE_MOBILE),
            linha(3, "k-paulo", "Paulo Freitas", "(34) 3214-5566", "+553432145566", Phone.TYPE_WORK),
            linha(1, "k-andre", "André Souza", "(34) 9811-2020"),
            linha(3, "k-paulo", "Paulo Freitas", "34998761122"),
            linha(4, "k-custom", "Distribuidora Gelo", "(34) 3232-1100", null, Phone.TYPE_CUSTOM, "Plantão"),
        )

        val lidos = lidos()

        assertEquals(listOf("André Souza", "Carlos Mendes", "Distribuidora Gelo", "Paulo Freitas"), lidos.contatos.map { it.nome })
        assertFalse(lidos.truncado)
        val andre = lidos.contatos.first { it.nome == "André Souza" }
        // Três escritas do mesmo número, uma só fica, e a primeira que chegou.
        assertEquals(listOf("(34) 99811-2020"), andre.numeros.map { it.numero })
        assertEquals("+5534998112020", andre.numeros.single().numeroNormalizado)
        assertEquals(1L, andre.contactId)
        assertEquals("k-andre", andre.chave)
        val paulo = lidos.contatos.first { it.nome == "Paulo Freitas" }
        assertEquals(listOf("(34) 99876-1122", "(34) 3214-5566"), paulo.numeros.map { it.numero })
        assertEquals(listOf(Phone.TYPE_MOBILE, Phone.TYPE_WORK), paulo.numeros.map { it.tipo })
        val gelo = lidos.contatos.first { it.nome == "Distribuidora Gelo" }
        assertEquals(Phone.TYPE_CUSTOM, gelo.numeros.single().tipo)
        assertEquals("Plantão", gelo.numeros.single().rotulo)
    }

    @Test
    fun `same number in two different contacts stays in both`() {
        ContatosProviderFalso.linhas = listOf(
            linha(10, "k-rafael-1", "Rafael", "(34) 99771-0045"),
            linha(11, "k-rafael-2", "Rafael", "(34) 99771-0045"),
        )

        val contatos = lidos().contatos

        assertEquals(2, contatos.size)
        assertEquals(listOf("k-rafael-1", "k-rafael-2"), contatos.map { it.chave })
        assertTrue(contatos.all { it.numeros.size == 1 })
    }

    @Test
    fun `contact without phone is skipped`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1, "k-andre", "André Souza", "(34) 99811-2020"),
            linha(2, "k-sem-1", "Bruno Lima", null),
            linha(3, "k-sem-2", "Felipe Ramos", "   "),
            linha(4, "k-sem-3", "Marcos Silva", "***"),
            linha(5, "k-sem-4", "Renato Dias", "+55 12"),
            // Um contato com um número ruim e outro bom fica, só com o bom.
            linha(6, "k-misto", "Thiago", "abc"),
            linha(6, "k-misto", "Thiago", "(34) 99102-7744"),
        )

        val contatos = lidos().contatos

        assertEquals(listOf("André Souza", "Thiago"), contatos.map { it.nome })
        assertEquals(listOf("(34) 99102-7744"), contatos.last().numeros.map { it.numero })
    }

    @Test
    fun `security exception returns sem permissao`() {
        ContatosProviderFalso.aoConsultar = { throw SecurityException("sem READ_CONTACTS") }

        assertSame(LeituraContatos.SemPermissao, ler())
        assertEquals(0, ContatosProviderFalso.escritas.get())
    }

    @Test
    fun `reads off the main thread`() {
        ContatosProviderFalso.linhas = listOf(linha(1, "k-andre", "André Souza", "(34) 99811-2020"))
        // Quem chama (o teste) está na thread principal do Robolectric: a leitura tem de sair dela.
        assertTrue(Looper.getMainLooper().thread === Thread.currentThread())

        lidos()

        assertEquals(1, ContatosProviderFalso.consultas.size)
        assertFalse("a consulta rodou na thread principal", ContatosProviderFalso.consultas.single().naThreadPrincipal)
    }

    @Test
    fun `sorts by name with the portuguese collator not by code point`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1, "k-zeca", "Zeca Teste", "(34) 99000-0001"),
            linha(2, "k-bruno", "bruno lima", "(34) 99000-0002"),
            linha(3, "k-agata", "Ágata Teste", "(34) 99000-0003"),
            linha(4, "k-andre", "André Souza", "(34) 99000-0004"),
            linha(5, "k-rafael-b", "Rafael", "(34) 99000-0005"),
            linha(6, "k-rafael-a", "Rafael", "(34) 99000-0006"),
        )

        val ordem = lidos().contatos.map { it.chave }

        // Á conta como A, maiúscula e minúscula não separam, e nomes iguais ficam em ordem fixa pela chave.
        assertEquals(listOf("k-agata", "k-andre", "k-bruno", "k-rafael-a", "k-rafael-b", "k-zeca"), ordem)
    }

    @Test
    fun `contact name is cleaned of invisible marks and falls back to the number when empty`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1, "k-andre", "\u202AAndré\u00A0 Souza\u202C", "(34) 99811-2020"),
            linha(2, "k-vazio", "", "(34) 99000-0002"),
            linha(3, null, "Carlos Mendes", "(34) 99321-4455"),
        )

        val contatos = lidos().contatos

        assertEquals("André Souza", contatos.first { it.contactId == 1L }.nome)
        assertEquals("(34) 99000-0002", contatos.first { it.contactId == 2L }.nome)
        // Sem chave do contato no celular, a identidade vira o número do contato (nunca fica em branco).
        assertEquals("id:3", contatos.first { it.contactId == 3L }.chave)
    }

    @Test
    fun `ceiling is 5000 contacts in name order`() {
        fun contato(i: Int) = linha(i.toLong(), "k$i", "Contato %04d".format(i), "(34) 9%08d".format(i))
        ContatosProviderFalso.linhas = (0 until 5000).map(::contato)
        val exato = lidos()
        assertEquals(5000, exato.contatos.size)
        assertFalse(exato.truncado)

        // 5001, embaralhados: sai o último pelo nome, não o último que chegou.
        ContatosProviderFalso.linhas = (0..5000).map(::contato).reversed()
        val passou = lidos()
        assertEquals(5000, passou.contatos.size)
        assertTrue(passou.truncado)
        assertEquals("Contato 0000", passou.contatos.first().nome)
        assertEquals("Contato 4999", passou.contatos.last().nome)
    }

    @Test
    fun `read only call asks the phone table with a fixed projection and never writes`() {
        ContatosProviderFalso.linhas = listOf(linha(1, "k-andre", "André Souza", "(34) 99811-2020"))

        lidos()

        val consulta = ContatosProviderFalso.consultas.single()
        assertEquals(Phone.CONTENT_URI, consulta.uri)
        assertNull("sem filtro: o leitor traz tudo e o app filtra em memória", consulta.selecao)
        assertEquals(
            setOf(
                Phone.CONTACT_ID, Phone.LOOKUP_KEY, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER,
                Phone.NORMALIZED_NUMBER, Phone.TYPE, Phone.LABEL,
            ),
            consulta.projecao.toSet(),
        )
        assertEquals(0, ContatosProviderFalso.escritas.get())
    }

    @Test
    fun `provider without a cursor or with another failure returns falhou and cancellation is not swallowed`() {
        ContatosProviderFalso.aoConsultar = { null }
        assertSame(LeituraContatos.Falhou, ler())

        ContatosProviderFalso.aoConsultar = { throw IllegalStateException("provedor caiu") }
        assertSame(LeituraContatos.Falhou, ler())

        ContatosProviderFalso.aoConsultar = { throw CancellationException("cancelado") }
        assertThrows(CancellationException::class.java) { ler() }
    }

    @Test
    fun `empty address book is read as zero contacts`() {
        ContatosProviderFalso.linhas = emptyList()

        val lidos = lidos()

        assertTrue(lidos.contatos.isEmpty())
        assertFalse(lidos.truncado)
    }

    @Test
    fun `the cut at 5000 never separates two contacts with the same name`() {
        fun contato(i: Int) = linha(i.toLong(), "k$i", "Contato %04d".format(i), "(34) 9%08d".format(i))
        val base = (0 until 4999).map(::contato)
        val ze1 = linha(9001, "k-ze-1", "Zé Silva", "(34) 99000-9001")
        val ze2 = linha(9002, "k-ze-2", "zé silva", "(34) 99000-9002")

        // Os dois Zé são o 5000º e o 5001º: o corte cairia no meio deles, então os dois entram.
        ContatosProviderFalso.linhas = (base + ze1 + ze2).reversed()
        val juntos = lidos()
        assertEquals(5001, juntos.contatos.size)
        assertFalse("ninguém ficou de fora", juntos.truncado)
        assertEquals(listOf("k-ze-1", "k-ze-2"), juntos.contatos.takeLast(2).map { it.chave })

        // Com mais um contato depois deles, esse sim fica de fora e o aviso liga.
        val zulmira = linha(9003, "k-zulmira", "Zulmira Teste", "(34) 99000-9003")
        ContatosProviderFalso.linhas = base + ze1 + ze2 + zulmira
        val comSobra = lidos()
        assertEquals(5001, comSobra.contatos.size)
        assertTrue(comSobra.truncado)
        assertEquals("zé silva", comSobra.contatos.last().nome)
        assertTrue(comSobra.contatos.none { it.chave == "k-zulmira" })
    }

    @Test
    fun `the cut at 5000 keeps over-120 homonyms across an interleaved accented contact`() {
        val base = (0 until 4999).map { i -> linha(i.toLong(), "k$i", "%04d".format(i), "(34) 9%08d".format(i)) }
        val c1 = linha(9001, "k-a-1", "A".repeat(120), "(34) 99000-9001")
        val c2 = linha(9002, "k-a-2", "A".repeat(119) + "Á", "(34) 99000-9002")
        val c3 = linha(9003, "k-a-3", "A".repeat(120) + " Silva", "(34) 99000-9003")

        // No Collator(pt-BR, SECONDARY), "A"*119+"Á" ordena entre "A"*120 e "A"*120+" Silva";
        // mesmo assim c1 e c3 compartilham o contactNameKey120 e ficam juntos, enquanto c2 fica fora.
        ContatosProviderFalso.linhas = (base + c1 + c2 + c3).reversed()
        val lidos = lidos()

        assertEquals(5001, lidos.contatos.size)
        assertTrue(lidos.truncado)
        assertTrue(lidos.contatos.any { it.chave == "k-a-1" })
        assertTrue(lidos.contatos.any { it.chave == "k-a-3" })
        assertTrue(lidos.contatos.none { it.chave == "k-a-2" })
    }

    @Test
    fun `the cut at 5000 keeps 119-char emoji and trailing space homonyms across an interleaved accent`() {
        val base = (0 until 4999).map { i -> linha(i.toLong(), "k$i", "Contato %04d".format(i), "(34) 9%08d".format(i)) }
        val base119 = linha(9001, "k-z119", "Z".repeat(119), "(34) 99000-9001")
        val acento = linha(9002, "k-z119-acento", "Z".repeat(119) + "Á", "(34) 99000-9002")
        val emoji = linha(9003, "k-z119-emoji", "Z".repeat(119) + "\uD83D\uDE0E", "(34) 99000-9003")
        val espacoB = linha(9004, "k-z119-b", "Z".repeat(119) + " B", "(34) 99000-9004")

        ContatosProviderFalso.linhas = (base + base119 + acento + emoji).reversed()
        val comEmoji = lidos()
        assertEquals(5001, comEmoji.contatos.size)
        assertTrue(comEmoji.truncado)
        assertTrue(comEmoji.contatos.any { it.chave == "k-z119" })
        assertTrue(comEmoji.contatos.any { it.chave == "k-z119-emoji" })
        assertTrue(comEmoji.contatos.none { it.chave == "k-z119-acento" })

        ContatosProviderFalso.linhas = (base + base119 + acento + espacoB).reversed()
        val comEspacoB = lidos()
        assertEquals(5001, comEspacoB.contatos.size)
        assertTrue(comEspacoB.truncado)
        assertTrue(comEspacoB.contatos.any { it.chave == "k-z119" })
        assertTrue(comEspacoB.contatos.any { it.chave == "k-z119-b" })
        assertTrue(comEspacoB.contatos.none { it.chave == "k-z119-acento" })
    }

    @Test
    fun `the cut at 5000 keeps non-contiguous short homonyms outside collator folding`() {
        val base = (0 until 4999).map { i -> linha(i.toLong(), "k$i", "Contato %04d".format(i), "(34) 9%08d".format(i)) }
        val maiuscula = linha(9001, "k-o-mai", "\u00D8", "(34) 99000-9001")
        val intermediaria = linha(9002, "k-o-a", "\u00D8a", "(34) 99000-9002")
        val minuscula = linha(9003, "k-o-min", "\u00F8", "(34) 99000-9003")

        // No Collator(pt-BR, SECONDARY), "Ø" < "Øa" < "ø", mas contactNameKey120("Ø") == contactNameKey120("ø").
        ContatosProviderFalso.linhas = (base + maiuscula + intermediaria + minuscula).reversed()
        val lidos = lidos()

        assertEquals(5001, lidos.contatos.size)
        assertTrue(lidos.truncado)
        assertTrue(lidos.contatos.any { it.chave == "k-o-mai" })
        assertTrue(lidos.contatos.any { it.chave == "k-o-min" })
        assertTrue(lidos.contatos.none { it.chave == "k-o-a" })
    }

    @Test
    fun `the cut at 5000 negative controls exclude contacts strictly past the ceiling and keep untruncated ties`() {
        // (a) 5000 contatos antes do corte + homônimos após o teto: chaves fora do corte não entram.
        val base5000 = (0 until 5000).map { i -> linha(i.toLong(), "k$i", "%04d".format(i), "(34) 9%08d".format(i)) }
        val c2 = linha(9002, "k-a-2", "A".repeat(119) + "Á", "(34) 99000-9002")
        val c3 = linha(9003, "k-a-3", "A".repeat(120) + " Silva", "(34) 99000-9003")
        val c4 = linha(9004, "k-a-4", "A".repeat(120) + " Souza", "(34) 99000-9004")
        ContatosProviderFalso.linhas = (base5000 + c2 + c3 + c4).reversed()

        val aposTeto = lidos()
        assertEquals(5000, aposTeto.contatos.size)
        assertTrue(aposTeto.truncado)
        assertTrue(aposTeto.contatos.none { it.chave in setOf("k-a-2", "k-a-3", "k-a-4") })

        // (b) 4999 + "Zé Silva" + "zé silva": todos os 5001 entram e truncado permanece falso.
        val base4999 = (0 until 4999).map { i -> linha(i.toLong(), "k$i", "%04d".format(i), "(34) 9%08d".format(i)) }
        val ze1 = linha(9005, "k-ze-1", "Zé Silva", "(34) 99000-9005")
        val ze2 = linha(9006, "k-ze-2", "zé silva", "(34) 99000-9006")
        ContatosProviderFalso.linhas = (base4999 + ze1 + ze2).reversed()

        val todosComEmpate = lidos()
        assertEquals(5001, todosComEmpate.contatos.size)
        assertFalse(todosComEmpate.truncado)
        assertEquals(listOf("k-ze-1", "k-ze-2"), todosComEmpate.contatos.takeLast(2).map { it.chave })
    }

    @Test(timeout = 30_000)
    fun `reading 10000 contacts completes within timeout and keeps ceiling`() {
        ContatosProviderFalso.linhas = (0 until 10_000).map { i ->
            linha(i.toLong(), "k$i", "Contato %05d".format(i), "(34) 9%08d".format(i))
        }.reversed()

        val lidos = lidos()

        assertEquals(TETO_CONTATOS, lidos.contatos.size)
        assertTrue(lidos.truncado)
        assertEquals("Contato 00000", lidos.contatos.first().nome)
        assertEquals("Contato 04999", lidos.contatos.last().nome)
    }

    @Test
    fun `operator code number is kept through the normalized number`() {
        ContatosProviderFalso.linhas = listOf(
            // O celular guarda o número com o código da operadora; o formato internacional vem limpo.
            linha(1, "k-a", "André Souza", "015 34 99811-2020", "+5534998112020"),
            // Aqui o NUMBER nem é aceito (+55 com 16 dígitos): sem o normalizado o contato sumia.
            linha(2, "k-b", "Carlos Mendes", "+55 015 34 99321-4455", "+5534993214455"),
            // O mesmo telefone escrito direito e com a operadora é UM número só.
            linha(3, "k-c", "Paulo Freitas", "(34) 99876-1122", "+5534998761122"),
            linha(3, "k-c", "Paulo Freitas", "015 34 99876-1122", "+5534998761122"),
            // Um número de verdade diferente continua sendo outro.
            linha(3, "k-c", "Paulo Freitas", "015 34 3214-5566", "+553432145566"),
        )

        val contatos = lidos().contatos.associateBy { it.chave }

        assertEquals(listOf("015 34 99811-2020"), contatos.getValue("k-a").numeros.map { it.numero })
        assertEquals("+5534998112020", contatos.getValue("k-a").numeros.single().numeroNormalizado)
        assertEquals(listOf("+5534993214455"), contatos.getValue("k-b").numeros.map { it.numero })
        assertEquals(listOf("(34) 99876-1122", "015 34 3214-5566"), contatos.getValue("k-c").numeros.map { it.numero })
    }

    @Test
    fun `a normalized number is only trusted when it starts with plus and has enough digits`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1, "k-a", "André Souza", "(34) 99811-2020", "5534998112020"),
            linha(2, "k-b", "Carlos Mendes", "(34) 99321-4455", "+12"),
            // Sem normalizado válido e com o NUMBER recusado, o contato continua sem número e some.
            linha(3, "k-c", "Paulo Freitas", "+55 015 34 99876-1122", "5534998761122"),
        )

        val contatos = lidos().contatos

        assertEquals(listOf("André Souza", "Carlos Mendes"), contatos.map { it.nome })
        assertTrue(contatos.all { it.numeros.single().numeroNormalizado == null })
    }

    @Test
    fun `same phone with and without area code in one contact is a single number`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1, "k-a", "André Souza", "99811-2020"),
            linha(1, "k-a", "André Souza", "(34) 99811-2020"),
            linha(2, "k-b", "Carlos Mendes", "(34) 99321-4455"),
            linha(2, "k-b", "Carlos Mendes", "99321-4455"),
            // DDD diferente é outro número, mesmo com o resto igual.
            linha(3, "k-c", "Paulo Freitas", "(34) 99876-1122"),
            linha(3, "k-c", "Paulo Freitas", "(31) 99876-1122"),
            linha(3, "k-c", "Paulo Freitas", "99876-1122"),
        )

        val contatos = lidos().contatos.associateBy { it.chave }

        // Fica o número mais completo (o com DDD), qualquer que seja a ordem em que chegaram.
        assertEquals(listOf("(34) 99811-2020"), contatos.getValue("k-a").numeros.map { it.numero })
        assertEquals(listOf("(34) 99321-4455"), contatos.getValue("k-b").numeros.map { it.numero })
        assertEquals(listOf("(34) 99876-1122", "(31) 99876-1122"), contatos.getValue("k-c").numeros.map { it.numero })
    }

    @Test
    fun `mesmoTelefoneSemDuvidaDeDdd compares area codes when both have one and refuses doubt`() {
        val semDddNormalizado34 = NumeroContato("99000-1111", "+5534990001111", Phone.TYPE_MOBILE, null)
        val comDdd11 = NumeroContato("(11) 99000-1111", null, Phone.TYPE_MOBILE, null)
        val comDdd34 = NumeroContato("(34) 99000-1111", null, Phone.TYPE_MOBILE, null)
        val semDdd = NumeroContato("99000-1111", null, Phone.TYPE_MOBILE, null)
        val semDddSemNove = NumeroContato("9000-1111", null, Phone.TYPE_MOBILE, null)

        assertFalse(mesmoTelefoneSemDuvidaDeDdd(semDddNormalizado34, comDdd11))
        assertTrue(mesmoTelefoneSemDuvidaDeDdd(semDddNormalizado34, comDdd34))
        assertFalse(mesmoTelefoneSemDuvidaDeDdd(semDdd, comDdd34))
        assertFalse(mesmoTelefoneSemDuvidaDeDdd(semDddNormalizado34, semDdd))
        assertTrue(mesmoTelefoneSemDuvidaDeDdd(semDdd, semDddSemNove))
        // mesmoTelefone compara só as formas com DDD quando os dois têm DDD, e continua aceitando falta de DDD em um lado.
        assertFalse(mesmoTelefone(semDddNormalizado34, comDdd11))
        assertFalse(mesmoTelefone(comDdd11, semDddNormalizado34))
        assertTrue(mesmoTelefone(semDddNormalizado34, comDdd34))
        assertTrue(mesmoTelefone(semDdd, comDdd34))
        assertTrue(mesmoTelefone(semDddNormalizado34, semDdd))
    }

    @Test
    fun `reader keeps different area codes from normalized number separate and deduplicates dial extension keeping displayed text`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1, "k-a", "Maria", "99877-1203", "+5534998771203"),
            linha(1, "k-a", "Maria", "(11) 99877-1203", null),
            linha(2, "k-b", "Escritório", "011 3245-6789,12", null),
            linha(2, "k-b", "Escritório", "(11) 3245-6789", null),
        )

        val contatos = lidos().contatos.associateBy { it.chave }

        assertEquals(listOf("99877-1203", "(11) 99877-1203"), contatos.getValue("k-a").numeros.map { it.numero })
        assertEquals(listOf("011 3245-6789,12"), contatos.getValue("k-b").numeros.map { it.numero })
    }

    @Test
    fun `invisible-only name on earlier rows does not block reading the real name on a later row`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1, "k-inv-1", "\u200B\uFEFF\u200E", "(34) 99000-0001"),
            linha(1, "k-inv-1", "\u200C\u2066\u2069", "(34) 99000-0002"),
            linha(1, "k-inv-1", "Maria\u00A0Silva", "(34) 99000-0003"),
            linha(1, "k-inv-1", "Outro Nome", "(34) 99000-0004"),
            linha(2, "k-so-inv", "\u200B\uFEFF", "(34) 99000-0010"),
        )

        val contatos = lidos().contatos.associateBy { it.chave }

        assertEquals("Maria Silva", contatos.getValue("k-inv-1").nome)
        assertEquals(
            listOf("(34) 99000-0001", "(34) 99000-0002", "(34) 99000-0003", "(34) 99000-0004"),
            contatos.getValue("k-inv-1").numeros.map { it.numero },
        )
        assertEquals("(34) 99000-0010", contatos.getValue("k-so-inv").nome)
    }

    @Test
    fun `short service codes and text extensions without normalized number are discarded even alongside a valid number`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1, "k-ramal-so", "Ramal Puro", "102"),
            linha(1, "k-ramal-so", "Ramal Puro", "*123"),
            linha(1, "k-ramal-so", "Ramal Puro", "(11) 3333-4444 ramal 12"),
            linha(2, "k-misto-ramal", "Ana Escritorio", "(11) 3333-4444"),
            linha(2, "k-misto-ramal", "Ana Escritorio", "(11) 3333-4444 ramal 12"),
            linha(2, "k-misto-ramal", "Ana Escritorio", "102"),
            linha(2, "k-misto-ramal", "Ana Escritorio", "*123"),
        )

        val contatos = lidos().contatos

        assertEquals(listOf("k-misto-ramal"), contatos.map { it.chave })
        assertEquals(listOf("(11) 3333-4444"), contatos.single().numeros.map { it.numero })
    }

    @Test
    fun `invalid number with valid normalized number falls back to normalized number`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1, "k-ramal-norm", "Bruno Ramal", "(11) 3333-4444 ramal 12", "+551133334444"),
            linha(2, "k-curto-norm", "Carla Curto", "102", "+551133334444"),
            linha(2, "k-curto-norm", "Carla Curto", "*123", "+5511999990000"),
            linha(3, "k-dedup-norm", "Davi Dedup", "(11) 3333-4444"),
            linha(3, "k-dedup-norm", "Davi Dedup", "(11) 3333-4444 ramal 12", "+551133334444"),
        )

        val contatos = lidos().contatos.associateBy { it.chave }

        val bruno = contatos.getValue("k-ramal-norm")
        assertEquals(listOf("+551133334444"), bruno.numeros.map { it.numero })
        assertEquals("+551133334444", bruno.numeros.single().numeroNormalizado)

        val carla = contatos.getValue("k-curto-norm")
        assertEquals(listOf("+551133334444", "+5511999990000"), carla.numeros.map { it.numero })

        val davi = contatos.getValue("k-dedup-norm")
        assertEquals(listOf("(11) 3333-4444"), davi.numeros.map { it.numero })
    }

    @Test
    fun `valid brazilian numbers with and without mask remain accepted without normalized number`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1, "k-masc", "Com Mascara", "(11) 98888-7777"),
            linha(2, "k-sem-masc", "Sem Mascara", "1133334444"),
            linha(3, "k-sem-ddd", "Sem DDD", "988887777"),
            linha(4, "k-ddi", "Com DDI", "+55 11 98888-7777"),
        )

        val contatos = lidos().contatos.associateBy { it.chave }

        assertEquals(listOf("(11) 98888-7777"), contatos.getValue("k-masc").numeros.map { it.numero })
        assertEquals(listOf("1133334444"), contatos.getValue("k-sem-masc").numeros.map { it.numero })
        assertEquals(listOf("988887777"), contatos.getValue("k-sem-ddd").numeros.map { it.numero })
        assertEquals(listOf("+55 11 98888-7777"), contatos.getValue("k-ddi").numeros.map { it.numero })
    }
}
