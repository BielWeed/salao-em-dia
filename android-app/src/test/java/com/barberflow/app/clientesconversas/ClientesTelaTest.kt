package com.barberflow.app.clientesconversas

import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

/** O nome que a folha de editar diz que o WhatsApp mostra (lógica pura). Elenco inventado do desenho. */
class ClientesTelaTest {
    private fun cliente(nome: String, source: String? = null) = ClientEntity(id = "c-" + nome.lowercase().replace(' ', '-'), name = nome, phone = "", source = source, nameConfirmed = true)

    private fun conversa(id: String, rotulo: String, clientId: String?, blocked: Boolean = false, lastSeenAt: Long = 1_000L) = MessagingBindingEntity(
        conversationId = "wa:" + id.padEnd(64, '0'), displayLabel = rotulo, clientId = clientId, paused = false,
        lastSeenAt = lastSeenAt, blocked = blocked,
    )

    @Test
    fun `a real conversation label wins over the name in the app`() {
        val gustavo = cliente("Gustavo Reis")
        assertEquals("Gus", nomeNoWhatsAppDe(gustavo, listOf(conversa("g1", "  Gus  ", gustavo.id))))
    }

    @Test
    fun `active conversations come before blocked ones and real ones before the marker`() {
        val diego = cliente("Diego Costa")
        val marcador = MessagingBindingEntity(
            conversationId = preBlockId("cliente:${diego.id}"), displayLabel = "Diego C.", clientId = diego.id, paused = true,
            lastSeenAt = 0L, blocked = true,
        )
        val bloqueada = conversa("d1", "Diego Bloqueado", diego.id, blocked = true)
        val ativa = conversa("d2", "Diego Ativo", diego.id)
        assertEquals("Diego Ativo", nomeNoWhatsAppDe(diego, listOf(marcador, bloqueada, ativa)))
        assertEquals("Diego Bloqueado", nomeNoWhatsAppDe(diego, listOf(marcador, bloqueada)))
        assertEquals("Diego C.", nomeNoWhatsAppDe(diego, listOf(marcador)))
    }

    @Test
    fun `a technical or blank label never counts and the contacts name is the fallback`() {
        val rafael = cliente("Rafael", source = encodeOrigem(OrigemCliente.Contatos("Rafael Souza")))
        assertEquals("Rafael Souza", nomeNoWhatsAppDe(rafael, listOf(conversa("r1", "wa:" + "a".repeat(64), rafael.id), conversa("r2", "   ", rafael.id))))
        assertEquals("Rafael Souza", nomeNoWhatsAppDe(rafael, emptyList()))
    }

    @Test
    fun `no clue means no notice and other peoples conversations never leak in`() {
        val paulo = cliente("Paulo Freitas")
        assertNull(nomeNoWhatsAppDe(paulo, emptyList()))
        assertNull(nomeNoWhatsAppDe(paulo, listOf(conversa("o1", "Outra Pessoa", "c-outra-pessoa"), conversa("o2", "Sem Cliente", null))))
        assertNull("rótulo técnico e sem origem dos contatos: sem aviso", nomeNoWhatsAppDe(paulo, listOf(conversa("p1", "wa:" + "b".repeat(64), paulo.id))))
    }

    @Test
    fun `corrigirEstaConversa uses pt-BR uppercase without Turkish dotted I`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val texto = ClientesTextos.corrigirEstaConversa("Silvio")
            assertEquals("ESTA CONVERSA APARECE COMO “SILVIO”", texto)
            assertFalse(texto.contains('\u0130'))
        } finally {
            Locale.setDefault(previous)
        }
    }
}
