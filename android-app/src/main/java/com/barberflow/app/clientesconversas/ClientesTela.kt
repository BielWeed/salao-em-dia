package com.barberflow.app.clientesconversas

import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.contactDisplayName
import com.barberflow.app.contatos.decodeOrigem
import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity

/**
 * O nome que o WhatsApp mostra para este cliente, para o aviso "No WhatsApp aparece como…" da folha de editar. Puro.
 *
 * Vale o rótulo de uma conversa de verdade (as ativas antes das bloqueadas), depois o do marcador de "bloquear antes de
 * escrever", depois o nome que veio dos contatos do celular. Rótulo vazio ou técnico ("wa:…") nunca vale: dizer que o
 * WhatsApp mostra um código seria mentira. Sem nenhuma pista: nulo, e a folha não mostra o aviso.
 */
internal fun nomeNoWhatsAppDe(cliente: ClientEntity, bindings: List<MessagingBindingEntity>): String? {
    val ordenadas = bindings.filter { it.clientId == cliente.id }
        .sortedWith(compareBy({ isContactPreBlock(it) }, { it.blocked }))
    for (binding in ordenadas) {
        val rotulo = rotuloVisivelDoWhatsApp(binding.displayLabel)
        if (rotulo != null) return rotulo
    }
    return (decodeOrigem(cliente.source) as? OrigemCliente.Contatos)?.nomeNoWhatsApp?.let(::rotuloVisivelDoWhatsApp)
}

internal fun rotuloVisivelDoWhatsApp(raw: String): String? {
    val semControle = buildString(raw.length) {
        for (c in raw) {
            if (!c.isISOControl() || c.isWhitespace()) append(c)
        }
    }
    val limpo = contactDisplayName(semControle)
    val sonda = limpo.replace("\u200D", "").trim()
    return limpo.takeIf { sonda.isNotEmpty() && !sonda.startsWith("wa:", ignoreCase = true) }
}
