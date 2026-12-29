package com.barberflow.app.barbearia

import com.barberflow.app.clientesconversas.FiltroClientes
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.clientesconversas.primeiroNomeDe
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class LetterCheckParity05118Test {
    private val loFillers = listOf(
        "\u3164",
        "\u115F",
        "\uFFA0",
        "\u1160",
    )

    @Test
    fun `hasSearchTextLetter ignores Lo fillers and detects BMP and supplementary letters`() {
        for (filler in loFillers) {
            assertFalse(filler, hasSearchTextLetter(filler))
            assertFalse(filler, hasSearchTextLetter("$filler+55 34 99877-1203"))
            assertFalse(filler, hasSearchTextLetter("$filler---"))
            assertTrue(filler, hasSearchTextLetter("${filler}Ana"))
            assertTrue(filler, hasSearchTextLetter("João$filler"))
        }

        assertFalse(hasSearchTextLetter(""))
        assertFalse(hasSearchTextLetter("   "))
        assertFalse(hasSearchTextLetter("1234567890"))
        assertFalse(hasSearchTextLetter("\u3164\u115F\uFFA0\u1160"))
        assertFalse(hasSearchTextLetter("💈 123"))
        assertTrue(hasSearchTextLetter("André"))
        assertTrue(hasSearchTextLetter("\uD801\uDC37"))
    }

    @Test
    fun `montarClientes BLOQUEADOS ignores Lo fillers for clients and strangers`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val now = LocalDateTime.of(2026, 12, 20, 9, 10).atZone(zone).toInstant().toEpochMilli()

        for (filler in loFillers) {
            val clienteZeca = ClientEntity("c-zeca", "Zeca", "(34) 99000-0001")
            val clienteAnaFiller = ClientEntity("c-ana", "${filler}Ana", "(34) 99000-0002")
            val clienteTelFiller = ClientEntity(
                "c-tel",
                "$filler+55 34 99877-1203",
                "(34) 99877-1203",
            )
            val clienteSimboloFiller = ClientEntity("c-sym", "$filler---", "(34) 99877-1206")
            val clients = listOf(
                clienteZeca,
                clienteAnaFiller,
                clienteTelFiller,
                clienteSimboloFiller,
            )

            val bindings = listOf(
                MessagingBindingEntity(
                    conversationId = "wa:" + "1".repeat(64),
                    displayLabel = "Zeca",
                    clientId = clienteZeca.id,
                    paused = false,
                    lastSeenAt = now,
                    blocked = true,
                ),
                MessagingBindingEntity(
                    conversationId = "wa:" + "2".repeat(64),
                    displayLabel = "${filler}Ana",
                    clientId = clienteAnaFiller.id,
                    paused = false,
                    lastSeenAt = now,
                    blocked = true,
                ),
                MessagingBindingEntity(
                    conversationId = "wa:" + "3".repeat(64),
                    displayLabel = "$filler+55 34 99877-1203",
                    clientId = clienteTelFiller.id,
                    paused = false,
                    lastSeenAt = now,
                    blocked = true,
                ),
                MessagingBindingEntity(
                    conversationId = "wa:" + "4".repeat(64),
                    displayLabel = "$filler---",
                    clientId = clienteSimboloFiller.id,
                    paused = false,
                    lastSeenAt = now,
                    blocked = true,
                ),
                MessagingBindingEntity(
                    conversationId = "wa:" + "a".repeat(64),
                    displayLabel = "$filler+55 34 99877-1204",
                    clientId = null,
                    paused = false,
                    lastSeenAt = now,
                    blocked = true,
                ),
                MessagingBindingEntity(
                    conversationId = "wa:" + "b".repeat(64),
                    displayLabel = "+55 34 99877-1205",
                    clientId = null,
                    paused = false,
                    lastSeenAt = now,
                    blocked = true,
                ),
                MessagingBindingEntity(
                    conversationId = "wa:" + "c".repeat(64),
                    displayLabel = "${filler}Bruno",
                    clientId = null,
                    paused = false,
                    lastSeenAt = now,
                    blocked = true,
                ),
            )

            val modelo = montarClientes(
                clients = clients,
                bindings = bindings,
                sessions = emptyList(),
                appointments = emptyList(),
                now = now,
                zone = zone,
                filtro = FiltroClientes.BLOQUEADOS,
            )

            assertEquals(7, modelo.linhas.size)
            assertEquals(
                setOf("Zeca", "${filler}Ana", "${filler}Bruno"),
                modelo.linhas.take(3).map { it.nome }.toSet(),
            )
            assertEquals(
                setOf(
                    "$filler+55 34 99877-1203",
                    "$filler---",
                    "$filler+55 34 99877-1204",
                    "+55 34 99877-1205",
                ),
                modelo.linhas.drop(3).map { it.nome }.toSet(),
            )
        }
    }

    @Test
    fun `montarClientes BLOQUEADOS recognizes supplementary letter as lettered name`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val now = LocalDateTime.of(2026, 12, 20, 9, 10).atZone(zone).toInstant().toEpochMilli()
        val deseret = ClientEntity("c-deseret", "\uD801\uDC37", "(34) 99000-0009")
        val bindings = listOf(
            MessagingBindingEntity(
                conversationId = "wa:" + "d".repeat(64),
                displayLabel = "\uD801\uDC37",
                clientId = deseret.id,
                paused = false,
                lastSeenAt = now,
                blocked = true,
            ),
            MessagingBindingEntity(
                conversationId = "wa:" + "e".repeat(64),
                displayLabel = "+55 34 99877-1205",
                clientId = null,
                paused = false,
                lastSeenAt = now,
                blocked = true,
            ),
        )

        val modelo = montarClientes(
            clients = listOf(deseret),
            bindings = bindings,
            sessions = emptyList(),
            appointments = emptyList(),
            now = now,
            zone = zone,
            filtro = FiltroClientes.BLOQUEADOS,
        )

        assertEquals(listOf("\uD801\uDC37", "+55 34 99877-1205"), modelo.linhas.map { it.nome })
    }

    @Test
    fun `primeiroNomeDe ignores Lo fillers on phone numbers and keeps first word for real names`() {
        for (filler in loFillers) {
            assertEquals(
                "$filler+55 34 99877-1203",
                primeiroNomeDe("$filler+55 34 99877-1203"),
            )
            assertEquals(
                "$filler (34) 99877-1203",
                primeiroNomeDe("  $filler (34) 99877-1203  "),
            )
            assertEquals("${filler}Bruno", primeiroNomeDe("${filler}Bruno Lima"))
        }

        assertEquals("+55 34 99877-1203", primeiroNomeDe("+55 34 99877-1203"))
        assertEquals("(34) 99877-1203", primeiroNomeDe("  (34) 99877-1203  "))
        assertEquals("Bruno", primeiroNomeDe("Bruno Lima"))
        assertEquals("André", primeiroNomeDe("  André Souza "))
        assertEquals("", primeiroNomeDe("   "))
        assertEquals("\u3164\u115F\uFFA0\u1160", primeiroNomeDe("\u3164\u115F\uFFA0\u1160"))
        assertEquals("💈 123", primeiroNomeDe("💈 123"))
        assertEquals("\uD801\uDC37", primeiroNomeDe("\uD801\uDC37 Silva"))
    }
}
