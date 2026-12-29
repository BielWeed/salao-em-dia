package com.barberflow.app.contatos

import com.barberflow.app.barbearia.MIN_PHONE_DIGITS
import com.barberflow.app.barbearia.isUnicodeSpace
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.safeTake
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

private val CONTATOS_LOCALE: Locale = Locale.forLanguageTag("pt-BR")

/** Separador invisível (U+2063) entre os campos que `clients.source` guarda quando o cliente veio dos contatos. */
private const val SEPARADOR_ORIGEM = '\u2063'
private const val ORIGEM_ROBO = "whatsapp"
private const val ORIGEM_CONTATOS = "contatos"
private const val NOME_MAX = 120

/** Marcas que o WhatsApp e o Android põem em volta de um nome e que ninguém enxerga (SHY, ALM, ZWSP, ZWNJ, direção do texto, WJ, U+2063, BOM). Preserva ZWJ (U+200D). */
internal fun marcaInvisivel(c: Char): Boolean =
    c == '\u00AD' || c == '\u061C' || c == '\u200B' || c == '\u200C' || c == '\u200E' || c == '\u200F' ||
        c in '\u202A'..'\u202E' || c == '\u2060' || c == '\u2063' || c in '\u2066'..'\u2069' || c == '\uFEFF'

private fun isContactSpace(c: Char): Boolean = isUnicodeSpace(c)

private fun isDisplayNameProbeSpace(c: Char): Boolean =
    c.isWhitespace() || Character.isSpaceChar(c) || c <= '\u0020' || c == '\u0085'

/**
 * Code points invisíveis, modificadores ou inválidos (ZWJ, seletores de variação BMP e suplementares, keycap,
 * fillers invisíveis, categoria Unicode `Cf` e surrogates UTF-16 isolados) ignorados apenas na sonda de
 * legibilidade — preservados no texto final para não quebrar emojis (exceto surrogates isolados, também
 * descartados em [contactDisplayName]).
 */
internal fun isIgnoredNameProbeCodePoint(cp: Int): Boolean {
    if (cp == 0x200D ||
        cp in 0xFE00..0xFE0F || // inclui \uFE0E e \uFE0F
        cp in 0xE0100..0xE01EF || // seletores de variação suplementares (VS17..VS256)
        cp == 0x20E3 ||
        cp == 0x034F ||
        cp in 0x115F..0x1160 ||
        cp in 0x17B4..0x17B5 ||
        cp == 0x180E ||
        cp == 0x2800 ||
        cp == 0x3164 ||
        cp == 0xFFA0 ||
        cp in 0x2061..0x2064
    ) {
        return true
    }
    val type = Character.getType(cp)
    return type == Character.FORMAT.toInt() || // inclui tags Unicode suplementares U+E0000..U+E007F e demais Cf
        type == Character.SURROGATE.toInt() // surrogates UTF-16 isolados (U+D800..U+DFFF)
}

/** Remove apenas os code points de [isIgnoredNameProbeCodePoint] para testar se resta algum caractere visível. */
internal fun stripIgnoredNameProbeCodePoints(value: String): String = buildString(value.length) {
    var i = 0
    while (i < value.length) {
        val cp = Character.codePointAt(value, i)
        val count = Character.charCount(cp)
        if (!isIgnoredNameProbeCodePoint(cp)) {
            append(value, i, i + count)
        }
        i += count
    }
}

/**
 * O nome como o WhatsApp o mostra, sem as marcas invisíveis, controles C0/DEL/C1 nem surrogates UTF-16
 * isolados, com qualquer espaço (inclusive o sem quebra e `\u0085`) virando um só e sem espaço nas pontas.
 * Preserva pares surrogates válidos (emojis), ZWJ (`\u200D`), maiúsculas e acentos, para poder ser mostrado ao dono.
 */
internal fun contactDisplayName(raw: String): String {
    val out = StringBuilder(raw.length)
    var espacoPendente = false
    var i = 0
    while (i < raw.length) {
        val cp = Character.codePointAt(raw, i)
        val count = Character.charCount(cp)
        when {
            Character.getType(cp) == Character.SURROGATE.toInt() -> Unit
            count == 1 && marcaInvisivel(raw[i]) -> Unit
            count == 1 && isContactSpace(raw[i]) -> espacoPendente = out.isNotEmpty()
            Character.isISOControl(cp) -> Unit
            else -> {
                if (espacoPendente) out.append(' ')
                espacoPendente = false
                out.append(raw, i, i + count)
            }
        }
        i += count
    }
    return Normalizer.normalize(out, Normalizer.Form.NFC)
}

/** Se o nome de contato tem pelo menos um caractere visível além de ZWJ, seletores de variação e fillers invisíveis. */
internal fun isReadableContactName(raw: String): Boolean {
    val shown = contactDisplayName(raw)
    if (shown.isEmpty()) return false
    return stripIgnoredNameProbeCodePoints(shown).trim(::isContactSpace).isNotEmpty()
}

/**
 * Se um nome já sanitizado para exibição tem conteúdo visível e não começa com o prefixo técnico `wa:`,
 * mesmo quando mascarado com ZWJ, seletores de variação ou fillers invisíveis.
 */
internal fun isReadableDisplayName(sanitized: String): Boolean {
    val probe = stripIgnoredNameProbeCodePoints(sanitized).trim(::isDisplayNameProbeSpace)
    return probe.isNotEmpty() && !probe.startsWith("wa:", ignoreCase = true)
}

/**
 * Chave para comparar o nome de um contato com o nome que o WhatsApp mostra: [contactDisplayName] em minúsculas pt-BR.
 * NÃO tira acento: "André" e "Andre" são pessoas diferentes.
 */
internal fun contactNameKey(raw: String): String =
    Normalizer.normalize(contactDisplayName(raw).lowercase(CONTATOS_LOCALE), Normalizer.Form.NFC)

/**
 * Chave de comparação com o mesmo corte em 120 caracteres aplicado ao que fica gravado em `displayLabel` e
 * `clients.source`, limpando marcas invisíveis e espaços antes do corte (mesmo critério de `ReconhecerNaPrimeiraMensagem`).
 */
internal fun contactNameKey120(raw: String): String {
    val limpo = contactDisplayName(raw)
    return contactNameKey(nomeParaOrigem(limpo) ?: limpo)
}

/** Sinais de máscara e pausa/ramal de telefone, com os hífens e traços especiais que alguns aparelhos usam para não quebrar o número na linha. */
private const val SINAIS_DE_TELEFONE = "+-(). ,;#*\u2010\u2011\u2012\u2013\u2212"

private fun textoPareceTelefone(shown: String): Boolean {
    var digitos = 0
    for (c in shown) {
        when {
            c in '0'..'9' -> digitos++
            c !in SINAIS_DE_TELEFONE -> return false
        }
    }
    return digitos >= MIN_PHONE_DIGITS
}

/**
 * O rótulo tem cara de número de telefone (só dígitos e sinais comuns de máscara), mesmo com ZWJ,
 * seletores de variação, fillers invisíveis ou tags Unicode `Cf`?
 */
internal fun pareceRotuloDeTelefone(raw: String): Boolean {
    val shown = contactDisplayName(raw)
    if (textoPareceTelefone(shown)) return true
    val probe = stripIgnoredNameProbeCodePoints(shown).trim(::isContactSpace)
    return textoPareceTelefone(probe)
}

/**
 * Se este nome serve para reconhecer alguém. Nunca serve: vazio, "Conversa" (o rótulo que o app inventa), um nome que
 * começa com "~" (o WhatsApp mostra assim quem NÃO está nos contatos) e um rótulo com cara de número de telefone.
 */
internal fun isMatchableLabel(raw: String): Boolean {
    val shown = contactDisplayName(raw)
    if (shown.isEmpty() || shown.startsWith("~")) return false
    if (shown.lowercase(CONTATOS_LOCALE) == "conversa") return false
    if (textoPareceTelefone(shown)) return false
    val probe = stripIgnoredNameProbeCodePoints(shown).trim(::isContactSpace)
    if (probe.isEmpty() || probe.startsWith("~")) return false
    if (probe.lowercase(CONTATOS_LOCALE) == "conversa") return false
    return !textoPareceTelefone(probe)
}

/** De onde veio o cliente. Vive em `clients.source` (texto livre que já existe) e volta inteiro na cópia de segurança. */
internal sealed interface OrigemCliente {
    /** Cadastrado pelo dono (`source` nulo). */
    object Manual : OrigemCliente

    /** Cadastrado pelo robô (`source = "whatsapp"`): o limite de 2 horários vale só para ele. */
    object Robo : OrigemCliente

    /**
     * Trazido dos contatos do celular, com o nome no WhatsApp e o apelido (o nome antigo) quando houver.
     *
     * [chaveHash] é a identidade do contato no celular: o MESMO hash que o [preBlockId] faz da chave do contato (`LOOKUP_KEY`).
     * É só por ela que a T14 reconhece o cliente quando o contato é renomeado; cliente sem ela (formato antigo) nunca é
     * renomeado. Para criar o cliente, use [origemTrazidaDoContato], que já a grava.
     */
    data class Contatos(val nomeNoWhatsApp: String? = null, val apelido: String? = null, val chaveHash: String? = null) : OrigemCliente
}

/** O formato do hash de [OrigemCliente.Contatos.chaveHash]: o de [preBlockId] ("wa:" + 64 hex minúsculos). */
private val FORMATO_HASH = Regex("wa:[0-9a-f]{64}")

/**
 * A origem de um cliente trazido do contato [contato], JÁ com a chave dele. É esta a função que a T13 chama ao criar o
 * cliente; o `source` que ela gera (via [encodeOrigem]) é o que a T14 precisa para aprender o nome novo se o contato for
 * renomeado. Quem limpar o nome pendente depois (o robô, ao reconhecer a primeira mensagem) deve fazer `copy(nomeNoWhatsApp = null)`
 * e não montar um [OrigemCliente.Contatos] novo, senão perde a chave.
 */
internal fun origemTrazidaDoContato(contato: ContatoCelular, nomeNoWhatsApp: String?, apelido: String? = null): OrigemCliente.Contatos =
    OrigemCliente.Contatos(nomeNoWhatsApp, apelido, preBlockId(contato.chave))

/**
 * Um nome como ele fica gravado em `clients.source`: sem o separador, sem espaço nas pontas e cortado em 120. Quem compara um nome
 * da agenda com um nome já gravado passa os dois por aqui (nome com mais de 120 caracteres nunca bateria com a versão cortada).
 */
internal fun nomeParaOrigem(raw: String): String? = campoOrigem(raw)

private fun campoOrigem(valor: String?): String? =
    valor
        ?.filterNot { it == SEPARADOR_ORIGEM }
        ?.trim(::isDisplayNameProbeSpace)
        ?.let { safeTake(it, NOME_MAX) }
        ?.trimEnd(::isDisplayNameProbeSpace)
        ?.takeIf(::isReadableContactName)

/**
 * O texto que vai em `clients.source`: `null`, "whatsapp", "contatos", "contatos⁣nome", "contatos⁣nome⁣apelido" ou, com a
 * chave do contato, "contatos⁣nome⁣apelido⁣chave" (nome e apelido podem ficar vazios, a posição se mantém).
 */
internal fun encodeOrigem(origem: OrigemCliente): String? = when (origem) {
    OrigemCliente.Manual -> null
    OrigemCliente.Robo -> ORIGEM_ROBO
    is OrigemCliente.Contatos -> {
        val nome = campoOrigem(origem.nomeNoWhatsApp)
        val apelido = campoOrigem(origem.apelido)
        val hash = origem.chaveHash?.takeIf { FORMATO_HASH.matches(it) }
        when {
            hash != null -> "$ORIGEM_CONTATOS$SEPARADOR_ORIGEM${nome.orEmpty()}$SEPARADOR_ORIGEM${apelido.orEmpty()}$SEPARADOR_ORIGEM$hash"
            apelido != null -> "$ORIGEM_CONTATOS$SEPARADOR_ORIGEM${nome.orEmpty()}$SEPARADOR_ORIGEM$apelido"
            nome != null -> "$ORIGEM_CONTATOS$SEPARADOR_ORIGEM$nome"
            else -> ORIGEM_CONTATOS
        }
    }
}

/**
 * Inverso de [encodeOrigem]. Texto que não é nosso cai em [OrigemCliente.Manual]: nunca vira "robô" por engano. Os formatos de
 * dois e três campos (de antes da chave) continuam lendo, com a chave nula.
 */
internal fun decodeOrigem(source: String?): OrigemCliente = when {
    source == null -> OrigemCliente.Manual
    source == ORIGEM_ROBO -> OrigemCliente.Robo
    source == ORIGEM_CONTATOS -> OrigemCliente.Contatos()
    source.startsWith("$ORIGEM_CONTATOS$SEPARADOR_ORIGEM") -> {
        // limit = 4: com o limite de 3 a chave ficaria colada no apelido.
        val partes = source.split(SEPARADOR_ORIGEM, limit = 4)
        OrigemCliente.Contatos(
            nomeNoWhatsApp = partes.getOrNull(1)?.takeIf { it.isNotBlank() },
            apelido = partes.getOrNull(2)?.takeIf { it.isNotBlank() },
            chaveHash = partes.getOrNull(3)?.takeIf { FORMATO_HASH.matches(it) },
        )
    }
    else -> OrigemCliente.Manual
}

/**
 * Identidade do marcador de "bloquear antes de escrever": `wa:` + SHA-256 de "bf-contato:" + semente (64 hex minúsculos,
 * o formato que o robô e a cópia de segurança aceitam). A semente é a chave do contato no celular, ou "cliente:" + id.
 * Esta conta nunca pode mudar: os marcadores já gravados deixariam de ser achados.
 */
internal fun preBlockId(semente: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest("bf-contato:$semente".toByteArray(Charsets.UTF_8))
    return "wa:" + digest.joinToString("") { "%02x".format(it) }
}

/** Marcador de bloqueio: linha bloqueada com `lastSeenAt = 0`. Conversa de verdade sempre tem `lastSeenAt` maior que zero. */
internal fun isContactPreBlock(binding: MessagingBindingEntity): Boolean = binding.blocked && binding.lastSeenAt == 0L
