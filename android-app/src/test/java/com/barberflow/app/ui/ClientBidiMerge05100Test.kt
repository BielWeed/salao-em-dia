package com.barberflow.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import com.barberflow.app.barbearia.clientPhoneErrorText
import com.barberflow.app.barbearia.findDuplicateClientByPhone
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.limitClientPhone
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phoneMatchesDigitQuery
import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.barbearia.stripInvisibleFormatMarks
import com.barberflow.app.clientesconversas.ClienteEditarSheet
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.EscolherClienteConteudo
import com.barberflow.app.clientesconversas.PodeRemover
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.screens.mergeEditedClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Regressoes do lote 0.5.100-client-bidi-merge:
 * - Marcas bidi/invisiveis em telefone e nome (ALTA #1).
 * - mergeEditedClient preserva phone alterado em background (BAIXA #7).
 * - EscolherClienteConteudo expoe selectableGroup na LazyColumn (BAIXA #6).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientBidiMerge05100Test : ClientesSheetHarness() {
    private var aberta by mutableStateOf(true)

    private fun abrirEditar(cliente: ClientEntity?) {
        aberta = true
        val todos = clientesNoBanco.toList()
        val dele = conversasDoBanco().filter { it.clientId != null && it.clientId == cliente?.id }
        mostrar {
            if (aberta) {
                ClienteEditarSheet(
                    cliente = cliente,
                    clientes = todos,
                    nomeNoWhatsApp = null,
                    conversasDoCliente = dele,
                    remocao = PodeRemover.Pode,
                    zone = zone,
                    db = db,
                    acoes = acoes,
                    host = hostAgora(),
                    onFechar = { aberta = false },
                    onUsarCliente = {},
                )
            }
        }
    }

    @Test(timeout = 30_000)
    fun `stripInvisibleFormatMarks fast path and zwj behavior`() {
        val clean = "+55 34 99123-4567"
        assertSame(clean, stripInvisibleFormatMarks(clean))
        assertSame(clean, stripInvisibleFormatMarks(clean, preserveZwj = true))

        val allMarks = "\u00AD\u061C\u200B\u200C\u200D\u200E\u200F" +
            "\u202A\u202B\u202C\u202D\u202E\u2060\u2063\u2066\u2067\u2068\u2069\uFEFF"
        assertEquals("AB", stripInvisibleFormatMarks("A${allMarks}B"))
        assertEquals("A\u200DB", stripInvisibleFormatMarks("A${allMarks}B", preserveZwj = true))

        val family = "\uD83D\uDC68\u200D\uD83D\uDC69"
        assertEquals(
            "Ana $family",
            stripInvisibleFormatMarks("\u202EAna\u200E $family\u2066", preserveZwj = true),
        )
        assertEquals("+55 34 99999-9999", limitClientPhone("\u200E+55 34 99999\u200D-9999"))
        assertEquals("1".repeat(64), limitClientPhone("\u200E" + "1".repeat(64)))
    }

    @Test(timeout = 30_000)
    fun `lrm plus55 without ddd is rejected and asks for ddd`() {
        val bidiPlus55 = "\u200E+55 99999-9999"
        assertFalse(isValidClientPhone(bidiPlus55))
        assertEquals(
            "Com +55, coloque o DDD: por exemplo +55 34 99999-9999.",
            clientPhoneErrorText(bidiPlus55),
        )
        assertEquals("", phoneComparisonKey(bidiPlus55))
        assertFalse(phonesMatchForComparison(bidiPlus55, "(55) 99999-9999"))
        assertEquals("+55 99999-9999", formatPhone(bidiPlus55))

        val bidi0055 = "\u200E0055 99999-9999"
        assertFalse(isValidClientPhone(bidi0055))
        assertEquals(
            "Com 0055, coloque o DDD: por exemplo 0055 34 99999-9999.",
            clientPhoneErrorText(bidi0055),
        )

        val bidiExcess = "\u200E+55 34 99999-99999"
        assertFalse(isValidClientPhone(bidiExcess))
        assertEquals(
            "Com +55, há dígitos a mais: por exemplo +55 34 99999-9999.",
            clientPhoneErrorText(bidiExcess),
        )
        assertFalse(isValidClientPhone("\u200E" + "1".repeat(64)))
        assertFalse(isValidClientPhone("\u200E+55 34 99999-9999," + "1".repeat(46)))
        assertFalse(isValidClientPhone("\u200E"))
        assertFalse(isValidClientPhone("\u200E".repeat(65)))
    }

    @Test(timeout = 30_000)
    fun `lrm foreign phone matches plain foreign and keeps foreign format`() {
        val bidiForeign = "\u200E+1 555 123 4567"
        val plainForeign = "+1 555 123 4567"
        assertTrue(isValidClientPhone(bidiForeign))
        assertEquals("15551234567", phoneComparisonKey(bidiForeign))
        assertTrue(phonesMatchForComparison(bidiForeign, plainForeign))
        assertTrue(phonesMatchForComparison(bidiForeign, "001 555 123 4567"))
        assertFalse(phonesMatchForComparison(bidiForeign, "+55 15 55123-4567"))
        assertEquals(plainForeign, formatPhone(bidiForeign))
        assertTrue(phoneMatchesDigitQuery(bidiForeign, "+1 555"))

        val existing = ClientEntity("c-us", "John", plainForeign)
        assertEquals(existing, findDuplicateClientByPhone(bidiForeign, listOf(existing)))
        assertEquals("00351 912 345 678", formatPhone("\u200E00351 912 345 678"))
        assertTrue(phonesMatchForComparison("\u200E00 351 912 345 678", "+351 912 345 678"))
    }

    @Test(timeout = 30_000)
    fun `sheet strips bidi from name keeping zwj and rejects bidi plus55`() {
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69"
        abrirEditar(null)

        digitar(ClientesTextos.CAMPO_NOME, "\u202EAna\u200E $family\u2066")
        digitar(ClientesTextos.CAMPO_TELEFONE, "\u200E+55 99999-9999")
        clicar(ClientesTextos.ADICIONAR_CLIENTE)
        mostra("Com +55, coloque o DDD: por exemplo +55 34 99999-9999.")
        assertTrue(clientesDoBanco().isEmpty())
        assertTrue(aberta)

        digitar(ClientesTextos.CAMPO_TELEFONE, "\u200E+1 555 123\u200D 4567")
        clicar(ClientesTextos.ADICIONAR_CLIENTE)
        esperar("salvou nome sem bidi e com emoji ZWJ") {
            clientesDoBanco().any { it.name == "Ana $family" }
        }
        val salvo = clientesDoBanco().single()
        assertEquals("Ana $family", salvo.name)
        assertEquals("+1 555 123 4567", salvo.phone)
        esperar("folha fechou") { !aberta }
    }

    @Test(timeout = 30_000)
    fun `mergeEditedClient preserves background phone when only name changes`() {
        val updatedInBg = ClientEntity(
            id = "wa-1",
            name = "Carlos",
            phone = "(34) 99888-7777",
            source = "whatsapp",
            nameConfirmed = false,
        )

        val nameOnly = mergeEditedClient(
            existing = updatedInBg,
            initialName = "Carlos",
            submittedName = "Carlos Silva",
            submittedPhone = "",
            targetId = "wa-1",
            initialPhone = "",
        )
        assertEquals("Carlos Silva", nameOnly.name)
        assertEquals("(34) 99888-7777", nameOnly.phone)
        assertTrue(nameOnly.nameConfirmed)

        val phoneChanged = mergeEditedClient(
            existing = updatedInBg,
            initialName = "Carlos",
            submittedName = "Carlos",
            submittedPhone = "(34) 99123-4567",
            targetId = "wa-1",
            initialPhone = "",
        )
        assertEquals("Carlos", phoneChanged.name)
        assertEquals("(34) 99123-4567", phoneChanged.phone)
        assertFalse(phoneChanged.nameConfirmed)

        val phoneCleared = mergeEditedClient(
            existing = updatedInBg,
            initialName = "Carlos",
            submittedName = "Carlos",
            submittedPhone = "",
            targetId = "wa-1",
            initialPhone = "(34) 99111-2222",
        )
        assertEquals("", phoneCleared.phone)
    }

    @Test(timeout = 30_000)
    fun `sheet edit keeps background phone when only name is edited`() {
        val inicial = cliente("Carlos", telefone = "", source = "whatsapp")
        semear(listOf(inicial))
        abrirEditar(inicial)

        runBlocking { db.dao().saveClient(inicial.copy(phone = "(34) 99888-7777")) }
        digitar(ClientesTextos.CAMPO_NOME, "Carlos Eduardo")
        clicar(ClientesTextos.SALVAR_CLIENTE)

        esperar("nome atualizado preservando telefone do fundo") {
            clienteNoBanco(inicial.id)?.name == "Carlos Eduardo"
        }
        assertEquals("(34) 99888-7777", clienteNoBanco(inicial.id)?.phone)
        esperar("folha fechou") { !aberta }
    }

    @Test(timeout = 30_000)
    fun `EscolherClienteConteudo exposes selectableGroup on LazyColumn`() {
        mostrar {
            EscolherClienteConteudo(
                titulo = "Escolher cliente",
                candidatos = listOf(cliente("Ana"), cliente("Bruno")),
                escolhido = null,
                ocupado = false,
                erro = null,
                onEscolher = {},
                onVoltar = {},
                onConfirmar = {},
            )
        }
        val groupNode = allNodes().firstOrNull { node ->
            node.config.contains(SemanticsProperties.SelectableGroup) &&
                node.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        }
        assertNotNull("LazyColumn precisa expor SelectableGroup", groupNode)
    }
}
