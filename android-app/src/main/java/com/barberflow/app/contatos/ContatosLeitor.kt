package com.barberflow.app.contatos

import android.content.ContentResolver
import android.database.Cursor
import android.provider.ContactsContract.CommonDataKinds.Phone
import com.barberflow.app.barbearia.MIN_PHONE_DIGITS
import com.barberflow.app.barbearia.hasCompletePhoneKey
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phonesMatchForComparison
import java.text.Collator
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Quantos contatos a lista mostra, pelo menos (mantém os primeiros [TETO_CONTATOS] mais contatos posteriores com o mesmo [contactNameKey120], para não separar homônimos). Ficou gente de fora: [LeituraContatos.Lidos.truncado] avisa. */
internal const val TETO_CONTATOS = 5000

/** Um número de um contato, como o celular o guarda. */
internal data class NumeroContato(
    /** Como o dono vê o número nos contatos (com máscara). É este que a lista mostra. */
    val numero: String,
    /** O mesmo número no formato internacional, quando o celular sabe. */
    val numeroNormalizado: String?,
    /** `Phone.TYPE_*` (celular, trabalho, outro, personalizado...). */
    val tipo: Int,
    /** O nome que o dono deu ao tipo, só quando o tipo é personalizado. */
    val rotulo: String?,
)

/** Uma pessoa dos contatos do celular, já com os números sem repetição. */
internal data class ContatoCelular(
    val contactId: Long,
    /**
     * Identidade da pessoa nos contatos (`LOOKUP_KEY`; sem ela, "id:" + o número do contato). Serve de semente do
     * marcador de bloqueio e de chave da escolha na tela.
     */
    val chave: String,
    /** O nome como o WhatsApp o mostra (sem marcas invisíveis). Sem nome nos contatos, vale o primeiro número. */
    val nome: String,
    /** Pelo menos um. Dois números do mesmo telefone (máscara, +55, 9º dígito) contam como um só. */
    val numeros: List<NumeroContato>,
)

/**
 * Remove marcas invisíveis de controle/formatação bidi (incluindo `\u200B`-`\u200F`, `\u202A`-`\u202E`,
 * `\u2060`, `\u2066`-`\u2069`, `\uFEFF`, além das demais marcas de [marcaInvisivel]) e espaços nas pontas.
 */
private fun limparNumeroDeMarcasInvisiveis(raw: String?): String {
    if (raw.isNullOrEmpty()) return ""
    var primeiroInvisivel = -1
    for (i in raw.indices) {
        val c = raw[i]
        if (marcaInvisivel(c) || c == '\u200D') {
            primeiroInvisivel = i
            break
        }
    }
    if (primeiroInvisivel < 0) return raw.trim()
    val sb = StringBuilder(raw.length)
    sb.append(raw, 0, primeiroInvisivel)
    for (i in primeiroInvisivel + 1 until raw.length) {
        val c = raw[i]
        if (!marcaInvisivel(c) && c != '\u200D') sb.append(c)
    }
    return sb.toString().trim()
}

/**
 * O número no formato internacional que o celular calcula (`NORMALIZED_NUMBER`), só quando dá para confiar: começa com "+",
 * passa por [isValidClientPhone] e tem chave de comparação com pelo menos [MIN_PHONE_DIGITS] dígitos. Serve apenas para
 * COMPARAR (ou como reserva quando `NUMBER` não vale): nunca é gravado nos contatos nem substitui um `NUMBER` válido.
 */
internal fun numeroNormalizadoConfiavel(bruto: String?): String? {
    val texto = limparNumeroDeMarcasInvisiveis(bruto)
    if (!texto.startsWith("+") || !isValidClientPhone(texto)) return null
    return texto.takeIf { phoneComparisonKey(it).length >= MIN_PHONE_DIGITS }
}

/** As formas de um número que o app sabe comparar: o que o dono vê (se der) e o normalizado confiável (se houver). */
internal fun NumeroContato.formasParaComparar(): List<String> {
    val formas = ArrayList<String>(2)
    if (phoneComparisonKey(numero).isNotEmpty()) formas += numero
    val normalizado = numeroNormalizadoConfiavel(numeroNormalizado)
    if (normalizado != null && normalizado != numero) formas += normalizado
    return formas
}

internal fun NumeroContato.temDdd(): Boolean = formasParaComparar().any(::hasCompletePhoneKey)

/**
 * O mesmo telefone: quando os dois têm alguma forma com DDD (inclusive pelo número normalizado), compara só as formas com
 * DDD ([mesmoTelefoneSemDuvidaDeDdd]); quando só um ou nenhum tem DDD, compara todas as formas (máscara, +55, 9º dígito,
 * falta do DDD, operadora).
 */
internal fun mesmoTelefone(a: NumeroContato, b: NumeroContato): Boolean {
    if (a.temDdd() && b.temDdd()) return mesmoTelefoneSemDuvidaDeDdd(a, b)
    val formasB = b.formasParaComparar()
    return a.formasParaComparar().any { fa -> formasB.any { fb -> phonesMatchForComparison(fa, fb) } }
}

/**
 * Mesmo telefone sem supor DDD ausente: quando os dois têm DDD (inclusive pelo número normalizado), compara só as formas
 * com DDD; quando só um tem DDD, é dúvida e devolve falso.
 */
internal fun mesmoTelefoneSemDuvidaDeDdd(a: NumeroContato, b: NumeroContato): Boolean {
    val aTemDdd = a.temDdd()
    if (aTemDdd != b.temDdd()) return false
    if (!aTemDdd) return mesmoTelefone(a, b)
    val formasB = b.formasParaComparar().filter(::hasCompletePhoneKey)
    return a.formasParaComparar()
        .filter(::hasCompletePhoneKey)
        .any { fa -> formasB.any { fb -> phonesMatchForComparison(fa, fb) } }
}

/**
 * Os telefones que já foram dados a alguém, para perguntar "algum deles é o mesmo telefone deste?" ([contem]) sem varrer a lista
 * inteira a cada pergunta (o que gasta tempo ao quadrado com o número de contatos marcados).
 *
 * A resposta é a de `lista.any { mesmoTelefone(it, numero) }`: cada forma guardada vai para um balde pelos 8 últimos dígitos da
 * chave de comparação, separando as formas com DDD de quem tem DDD, as formas sem DDD de quem também tem DDD, e as formas de quem
 * não tem DDD em nenhuma forma. Assim, quando os dois lados têm DDD só as formas com DDD se comparam; quando só um (ou nenhum)
 * lado tem DDD, todas as formas entram. Em qualquer caso, duas formas só casam com [phonesMatchForComparison] se os 8 últimos
 * dígitos da chave coincidem. Um teste confere a equivalência com a varredura em muitas escritas do mesmo número.
 */
internal class TelefonesVistos {
    private val comDdd = HashMap<String, ArrayList<String>>()
    private val semDddDeQuemTemDdd = HashMap<String, ArrayList<String>>()
    private val deQuemNaoTemDdd = HashMap<String, ArrayList<String>>()

    fun adicionar(numero: NumeroContato) {
        val formas = numero.formasParaComparar()
        if (formas.isEmpty()) return
        val temDdd = formas.any(::hasCompletePhoneKey)
        for (forma in formas) {
            val key = phoneComparisonKey(forma)
            val destino = when {
                !temDdd -> deQuemNaoTemDdd
                hasCompletePhoneKey(forma) -> comDdd
                else -> semDddDeQuemTemDdd
            }
            destino.getOrPut(key.takeLast(8)) { ArrayList(1) } += forma
        }
    }

    fun contem(numero: NumeroContato): Boolean {
        val formas = numero.formasParaComparar()
        if (formas.isEmpty()) return false
        val formasComDdd = formas.filter(::hasCompletePhoneKey)
        return if (formasComDdd.isNotEmpty()) {
            bate(comDdd, formasComDdd) || bate(deQuemNaoTemDdd, formas)
        } else {
            bate(comDdd, formas) || bate(semDddDeQuemTemDdd, formas) || bate(deQuemNaoTemDdd, formas)
        }
    }

    private fun bate(baldes: HashMap<String, ArrayList<String>>, formas: List<String>): Boolean {
        if (baldes.isEmpty()) return false
        return formas.any { forma ->
            baldes[balde(forma)]?.any { guardada -> phonesMatchForComparison(guardada, forma) } == true
        }
    }

    private fun balde(forma: String): String = phoneComparisonKey(forma).takeLast(8)
}

/**
 * Põe [novo] na lista sem repetir telefone. Repetido: fica o que já estava, a não ser que ele não tenha DDD e o novo tenha
 * (o mais completo vence, na mesma posição). Número sem nenhuma forma comparável não entra.
 */
internal fun juntarNumero(lista: MutableList<NumeroContato>, novo: NumeroContato) {
    if (novo.formasParaComparar().isEmpty()) return
    val i = lista.indexOfFirst { mesmoTelefone(it, novo) }
    when {
        i < 0 -> lista += novo
        !lista[i].temDdd() && novo.temDdd() -> lista[i] = novo
    }
}

internal sealed interface LeituraContatos {
    /** [truncado]: havia mais contatos que os mantidos pelo corte (os primeiros [TETO_CONTATOS] pelo nome mais contatos posteriores com o mesmo [contactNameKey120], para não separar homônimos). */
    data class Lidos(val contatos: List<ContatoCelular>, val truncado: Boolean) : LeituraContatos

    /** O celular negou a leitura dos contatos (a permissão não foi dada ou foi tirada). */
    object SemPermissao : LeituraContatos

    /** Os contatos não puderam ser lidos por outro motivo (o celular não respondeu). */
    object Falhou : LeituraContatos
}

internal interface ContatosFonte {
    suspend fun ler(): LeituraContatos
}

private val LOCALE_PT_BR: Locale = Locale.forLanguageTag("pt-BR")

/**
 * Ordena contatos pelo collator pt-BR (Á conta como A, maiúscula não separa), calculando `java.text.CollationKey`
 * uma vez por contato (mesmo padrão de `sortClientsForDisplay`). Empate: nome exato e depois a chave.
 */
internal fun ordenarContatosPorNome(contatos: List<ContatoCelular>): List<ContatoCelular> {
    if (contatos.size <= 1) return contatos
    val collator = Collator.getInstance(LOCALE_PT_BR).apply {
        strength = Collator.SECONDARY
        decomposition = Collator.CANONICAL_DECOMPOSITION
    }
    return contatos
        .map { contato -> contato to collator.getCollationKey(contato.nome) }
        .sortedWith { (a, keyA), (b, keyB) ->
            keyA.compareTo(keyB).takeIf { it != 0 }
                ?: a.nome.compareTo(b.nome).takeIf { it != 0 }
                ?: a.chave.compareTo(b.chave)
        }
        .map { it.first }
}

private val PROJECAO = arrayOf(
    Phone.CONTACT_ID,
    Phone.LOOKUP_KEY,
    Phone.DISPLAY_NAME_PRIMARY,
    Phone.NUMBER,
    Phone.NORMALIZED_NUMBER,
    Phone.TYPE,
    Phone.LABEL,
)

private class PessoaEmLeitura(val contactId: Long, val chave: String, var nome: String) {
    val numeros = ArrayList<NumeroContato>()
}

/**
 * Lê os contatos do celular. SÓ LEITURA: uma consulta em `Phone.CONTENT_URI`, fora da thread principal. Nada é gravado
 * nos contatos, nada vai para fora do aparelho e nada é anotado em registro nenhum (nome e telefone são do cliente).
 */
internal class AndroidContatosFonte(
    private val resolver: ContentResolver,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ContatosFonte {
    override suspend fun ler(): LeituraContatos = withContext(io) {
        try {
            lerContatos()
        } catch (_: SecurityException) {
            LeituraContatos.SemPermissao
        } catch (cancelado: CancellationException) {
            throw cancelado
        } catch (_: RuntimeException) {
            LeituraContatos.Falhou
        }
    }

    private fun lerContatos(): LeituraContatos {
        val pessoas = LinkedHashMap<Long, PessoaEmLeitura>()
        val cursor = resolver.query(Phone.CONTENT_URI, PROJECAO, null, null, null) ?: return LeituraContatos.Falhou
        cursor.use { acumular(it, pessoas) }
        val todos = pessoas.values.mapNotNull { pessoa ->
            if (pessoa.numeros.isEmpty()) return@mapNotNull null
            val nome = pessoa.nome.ifEmpty { pessoa.numeros.first().numero }
            ContatoCelular(pessoa.contactId, pessoa.chave, nome, pessoa.numeros.toList())
        }
        val ordenados = ordenarContatosPorNome(todos)
        if (ordenados.size <= TETO_CONTATOS) {
            return LeituraContatos.Lidos(ordenados, truncado = false)
        }
        // Nunca separa contatos com o mesmo contactNameKey120 mesmo quando o Collator(pt-BR, SECONDARY)
        // intercala um nome distinto (ex.: "A"*119 + "Á" entre "A"*120 e "A"*120 + " Silva", ou caixa fora da tabela):
        // mantém os primeiros TETO_CONTATOS mais contatos posteriores com mesmo contactNameKey120.
        val chavesNoCorte = HashSet<String>(TETO_CONTATOS * 2)
        for (i in 0 until TETO_CONTATOS) {
            chavesNoCorte += contactNameKey120(ordenados[i].nome)
        }
        val mantidos = ArrayList<ContatoCelular>(TETO_CONTATOS)
        for (i in 0 until TETO_CONTATOS) {
            mantidos += ordenados[i]
        }
        for (i in TETO_CONTATOS until ordenados.size) {
            if (contactNameKey120(ordenados[i].nome) in chavesNoCorte) {
                mantidos += ordenados[i]
            }
        }
        return LeituraContatos.Lidos(mantidos, truncado = mantidos.size < ordenados.size)
    }

    private fun acumular(cursor: Cursor, pessoas: MutableMap<Long, PessoaEmLeitura>) {
        val iId = cursor.getColumnIndexOrThrow(Phone.CONTACT_ID)
        val iChave = cursor.getColumnIndex(Phone.LOOKUP_KEY)
        val iNome = cursor.getColumnIndex(Phone.DISPLAY_NAME_PRIMARY)
        val iNumero = cursor.getColumnIndex(Phone.NUMBER)
        val iNormalizado = cursor.getColumnIndex(Phone.NORMALIZED_NUMBER)
        if (iNumero < 0 && iNormalizado < 0) throw IllegalArgumentException("coluna ${Phone.NUMBER} ausente")
        val iTipo = cursor.getColumnIndex(Phone.TYPE)
        val iRotulo = cursor.getColumnIndex(Phone.LABEL)
        while (cursor.moveToNext()) {
            if (cursor.isNull(iId)) continue
            val id = cursor.getLong(iId)
            val nomeLinha = if (iNome >= 0) contactDisplayName(cursor.getString(iNome).orEmpty()).takeIf(::isReadableContactName).orEmpty() else ""
            val existente = pessoas[id]
            val pessoa = if (existente != null) {
                if (existente.nome.isEmpty() && nomeLinha.isNotEmpty()) {
                    existente.nome = nomeLinha
                }
                existente
            } else {
                val chave = (if (iChave >= 0) cursor.getString(iChave)?.trim().orEmpty() else "").ifEmpty { "id:$id" }
                PessoaEmLeitura(id, chave, nomeLinha).also { pessoas[id] = it }
            }
            val numeroTexto = if (iNumero >= 0) limparNumeroDeMarcasInvisiveis(cursor.getString(iNumero)) else ""
            val normalizadoBruto = if (iNormalizado >= 0) limparNumeroDeMarcasInvisiveis(cursor.getString(iNormalizado)) else ""
            val bruto = numeroTexto.ifEmpty { normalizadoBruto }
            val normalizado = numeroNormalizadoConfiavel(normalizadoBruto.ifEmpty { null })
            // NUMBER que o app não aceita (curto, com letras/ramal, +55 quebrado, sem dígitos): vale o formato internacional, se o celular deu um bom.
            val numero = if (!isValidClientPhone(bruto) || phoneComparisonKey(bruto).isEmpty()) normalizado ?: continue else bruto
            juntarNumero(
                pessoa.numeros,
                NumeroContato(
                    numero = numero,
                    numeroNormalizado = normalizado,
                    tipo = if (iTipo < 0 || cursor.isNull(iTipo)) Phone.TYPE_OTHER else cursor.getInt(iTipo),
                    rotulo = if (iRotulo >= 0) cursor.getString(iRotulo)?.trim()?.takeIf { it.isNotEmpty() } else null,
                ),
            )
        }
    }
}
