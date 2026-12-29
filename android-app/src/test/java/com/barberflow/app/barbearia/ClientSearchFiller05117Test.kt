package com.barberflow.app.barbearia

import com.barberflow.app.clientesconversas.FiltroClientes
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class ClientSearchFiller05117Test {
    private val fillerPhoneQueries = listOf(
        "\u3164998771203",
        "\u115F34998771203",
        "\uFFA0998771203",
        "\u1160998771203",
    )

    @Test
    fun `filterClients and IndexedClientSearch ignore fillers in phone queries`() {
        val clients = listOf(
            ClientEntity("c1", "Maria Silva", "(34) 99877-1203"),
            ClientEntity("c2", "João Pedro", "(34) 99123-4567"),
        )
        val indexed = IndexedClientSearch.from(clients)

        for (query in fillerPhoneQueries) {
            assertEquals(query, listOf("c1"), filterClients(clients, query).map { it.id })
            assertEquals(query, listOf("c1"), indexed.filter(query).map { it.id })
        }

        // Controle negativo: busca textual normal ou letra + filler nao vira busca numerica.
        assertTrue(filterClients(clients, "Maria\u3164").isEmpty())
        assertTrue(indexed.filter("Maria\u3164").isEmpty())
        assertTrue(filterClients(clients, "Maria\u3164998771203").isEmpty())
        assertTrue(indexed.filter("Maria\u3164998771203").isEmpty())
        assertTrue(filterClients(clients, "\u3164").isEmpty())
        assertTrue(indexed.filter("\u3164").isEmpty())

        assertEquals(listOf("c2"), filterClients(clients, "João").map { it.id })
        assertEquals(listOf("c2"), indexed.filter("João").map { it.id })

        val withLiteralFiller = clients + ClientEntity("c3", "Maria\u3164", "(34) 99000-1111")
        val indexedWithLiteral = IndexedClientSearch.from(withLiteralFiller)
        assertEquals(listOf("c3"), filterClients(withLiteralFiller, "Maria\u3164").map { it.id })
        assertEquals(listOf("c3"), indexedWithLiteral.filter("Maria\u3164").map { it.id })
    }

    @Test
    fun `montarClientes ignores Lo fillers in phone queries and preserves normal text search`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val now = LocalDateTime.of(2026, 12, 20, 9, 10).atZone(zone).toInstant().toEpochMilli()
        val clients = listOf(
            ClientEntity("c1", "Maria Silva", "(34) 99877-1203"),
            ClientEntity("c2", "João Pedro", "(34) 99123-4567"),
        )
        val stranger = MessagingBindingEntity(
            conversationId = "wa:" + "1".repeat(64),
            displayLabel = "+55 34 99877-1203",
            clientId = null,
            paused = false,
            lastSeenAt = now,
        )

        for (query in fillerPhoneQueries) {
            val modelo = montarClientes(
                clients = clients,
                bindings = listOf(stranger),
                sessions = emptyList(),
                appointments = emptyList(),
                now = now,
                zone = zone,
                filtro = FiltroClientes.TODOS,
                busca = query,
            )
            assertEquals(query, listOf("c1"), modelo.linhas.map { it.clientId })
            assertEquals(query, listOf("+55 34 99877-1203"), modelo.queEscreveram.map { it.nome })
        }

        val negativeFiller = montarClientes(
            clients = clients,
            bindings = listOf(stranger),
            sessions = emptyList(),
            appointments = emptyList(),
            now = now,
            zone = zone,
            filtro = FiltroClientes.TODOS,
            busca = "Maria\u3164",
        )
        assertTrue(negativeFiller.linhas.isEmpty())
        assertTrue(negativeFiller.queEscreveram.isEmpty())

        val textMatch = montarClientes(
            clients = clients,
            bindings = listOf(stranger),
            sessions = emptyList(),
            appointments = emptyList(),
            now = now,
            zone = zone,
            filtro = FiltroClientes.TODOS,
            busca = "João",
        )
        assertEquals(listOf("c2"), textMatch.linhas.map { it.clientId })
        assertTrue(textMatch.queEscreveram.isEmpty())
    }

    @Test
    fun `formatDuplicatePhoneWarning and sortClientsForDisplay trim Unicode spaces`() {
        assertEquals(
            "Já existe um cliente com esse telefone: Maria.",
            formatDuplicatePhoneWarning("\u00A0Maria\u202F"),
        )

        val sorted = sortClientsForDisplay(
            listOf(
                ClientEntity("c2", "\u00A0Bruno", ""),
                ClientEntity("c1", "André", ""),
            ),
        )
        assertEquals(listOf("c1", "c2"), sorted.map { it.id })
    }
}
