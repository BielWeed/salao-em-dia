package com.barberflow.app.contatos

import android.content.ContentResolver
import android.database.Cursor
import android.provider.ContactsContract.CommonDataKinds.Phone
import com.barberflow.app.barbearia.MIN_PHONE_DIGITS
import com.barberflow.app.barbearia.digitsOnly
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phonesMatchForComparison
import java.text.Collator
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Quantos contatos a lista mostra, pelo menos (o corte só anda para frente, para não separar homônimos). Ficou gente de fora: [LeituraContatos.Lidos.truncado] avisa. */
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
 * O número no formato internacional que o celular calcula (`NORMALIZED_NUMBER`), só quando dá para confiar: começa com "+" e
 * tem dígitos de um telefone. Serve apenas para COMPARAR: nunca é gravado nos contatos nem vira o telefone do cliente por si.
 */
internal fun numeroNormalizadoConfiavel(bruto: String?): String? {
    val texto = bruto?.trim().orEmpty()
    if (!texto.startsWith("+")) return null
    if (digitsOnly(texto).length < MIN_PHONE_DIGITS) return null
    return texto.takeIf { phoneComparisonKey(it).isNotEmpty() }
}

/** As formas de um número que o app sabe comparar: o que o dono vê (se der) e o normalizado confiável (se houver). */
internal fun NumeroContato.formasParaComparar(): List<String> {
    val formas = ArrayList<String>(2)
    if (phoneComparisonKey(numero).isNotEmpty()) formas += numero
    val normalizado = numeroNormalizadoConfiavel(numeroNormalizado)
    if (normalizado != null && normalizado != numero) formas += normalizado
    return formas
}

internal fun NumeroContato.temDdd(): Boolean = formasParaComparar().any { phoneComparisonKey(it).length >= 10 }

/** O mesmo telefone: alguma forma de um bate com alguma forma do outro (máscara, +55, 9º dígito, falta do DDD, operadora). */
internal fun mesmoTelefone(a: NumeroContato, b: NumeroContato): Boolean {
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
    val formasB = b.formasParaComparar().filter { phoneComparisonKey(it).length >= 10 }
    return a.formasParaComparar()
        .filter { phoneComparisonKey(it).length >= 10 }
        .any { fa -> formasB.any { fb -> phonesMatchForComparison(fa, fb) } }
}

/**
 * Os telefones que já foram dados a alguém, para perguntar "algum deles é o mesmo telefone deste?" ([contem]) sem varrer a lista
 * inteira a cada pergunta (o que gasta tempo ao quadrado com o número de contatos marcados).
 *
 * A resposta é a de `lista.any { mesmoTelefone(it, numero) }`: cada forma guardada vai para um balde pelos 8 últimos dígitos da
 * chave de comparação, e a pergunta só compara, com [phonesMatchForComparison], as formas do MESMO balde. Isso não deixa
 * ninguém de fora porque, para duas formas serem o mesmo telefone, ou as chaves são iguais, ou uma é a outra sem o DDD (o final
 * de 8 ou 9 dígitos), ou os dois são internacionais com os mesmos dígitos: nos três casos os 8 últimos dígitos coincidem. Um
 * teste confere a equivalência com a varredura em muitas escritas do mesmo número.
 */
internal class TelefonesVistos {
    private val baldes = HashMap<String, ArrayList<String>>()

    fun adicionar(numero: NumeroContato) {
        for (forma in numero.formasParaComparar()) baldes.getOrPut(balde(forma)) { ArrayList(1) } += forma
    }

    fun contem(numero: NumeroContato): Boolean =
        numero.formasParaComparar().any { forma ->
            baldes[balde(forma)]?.any { guardada -> phonesMatchForComparison(guardada, forma) } == true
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
    /** [truncado]: havia mais contatos que o corte em [TETO_CONTATOS] (que não separa homônimos); ficam os primeiros pelo nome. */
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
            val nome = contactDisplayName(pessoa.nome).ifEmpty { pessoa.numeros.first().numero }
            ContatoCelular(pessoa.contactId, pessoa.chave, nome, pessoa.numeros.toList())
        }
        val ordenados = todos.sortedWith(porNome())
        // O corte nunca separa dois contatos com o mesmo nome: se visse só um, o reconhecimento ligaria o telefone dele
        // à conversa que também é do outro.
        var fim = minOf(TETO_CONTATOS, ordenados.size)
        while (fim in 1 until ordenados.size && contactNameKey(ordenados[fim].nome) == contactNameKey(ordenados[fim - 1].nome)) fim++
        return LeituraContatos.Lidos(ordenados.subList(0, fim).toList(), truncado = fim < ordenados.size)
    }

    private fun acumular(cursor: Cursor, pessoas: MutableMap<Long, PessoaEmLeitura>) {
        val iId = cursor.getColumnIndexOrThrow(Phone.CONTACT_ID)
        val iChave = cursor.getColumnIndexOrThrow(Phone.LOOKUP_KEY)
        val iNome = cursor.getColumnIndexOrThrow(Phone.DISPLAY_NAME_PRIMARY)
        val iNumero = cursor.getColumnIndexOrThrow(Phone.NUMBER)
        val iNormalizado = cursor.getColumnIndexOrThrow(Phone.NORMALIZED_NUMBER)
        val iTipo = cursor.getColumnIndexOrThrow(Phone.TYPE)
        val iRotulo = cursor.getColumnIndexOrThrow(Phone.LABEL)
        while (cursor.moveToNext()) {
            if (cursor.isNull(iId)) continue
            val id = cursor.getLong(iId)
            val pessoa = pessoas.getOrPut(id) {
                val chave = cursor.getString(iChave)?.trim().orEmpty().ifEmpty { "id:$id" }
                PessoaEmLeitura(id, chave, cursor.getString(iNome).orEmpty())
            }
            if (pessoa.nome.isBlank()) pessoa.nome = cursor.getString(iNome).orEmpty()
            val bruto = cursor.getString(iNumero)?.trim().orEmpty().ifEmpty { cursor.getString(iNormalizado)?.trim().orEmpty() }
            val normalizado = numeroNormalizadoConfiavel(cursor.getString(iNormalizado))
            // NUMBER que o app não entende (sem dígitos, +55 quebrado): vale o formato internacional, se o celular deu um bom.
            val numero = if (phoneComparisonKey(bruto).isEmpty()) normalizado ?: continue else bruto
            juntarNumero(
                pessoa.numeros,
                NumeroContato(
                    numero = numero,
                    numeroNormalizado = normalizado,
                    tipo = if (cursor.isNull(iTipo)) Phone.TYPE_OTHER else cursor.getInt(iTipo),
                    rotulo = cursor.getString(iRotulo)?.trim()?.takeIf { it.isNotEmpty() },
                ),
            )
        }
    }

    /** Nome pelo collator pt-BR (Á conta como A, maiúscula não separa); empate: nome exato e depois a chave, sempre a mesma ordem. */
    private fun porNome(): Comparator<ContatoCelular> {
        val collator = Collator.getInstance(LOCALE_PT_BR).apply {
            strength = Collator.SECONDARY
            decomposition = Collator.CANONICAL_DECOMPOSITION
        }
        return Comparator { a, b ->
            collator.compare(a.nome, b.nome).takeIf { it != 0 }
                ?: a.nome.compareTo(b.nome).takeIf { it != 0 }
                ?: a.chave.compareTo(b.chave)
        }
    }
}
