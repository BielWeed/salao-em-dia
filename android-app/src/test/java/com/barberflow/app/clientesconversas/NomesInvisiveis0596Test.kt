package com.barberflow.app.clientesconversas

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.screens.limitCatalogName
import com.barberflow.app.ui.ClientesSheetHarness
import com.barberflow.app.ui.FreshSandboxRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class NomesInvisiveis0596Test : ClientesSheetHarness() {
    private var aberta by mutableStateOf(true)

    private fun abrir(cliente: ClientEntity?) {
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

    @Test
    fun `new client with invisible marks or nbsp shows informe o nome and does not save`() {
        abrir(null)
        for (invisivel in listOf("\u200B", "\u200E", "\uFEFF", "\u00A0")) {
            digitar(ClientesTextos.CAMPO_NOME, invisivel)
            clicar(ClientesTextos.ADICIONAR_CLIENTE)
            mostra(ClientesTextos.INFORME_NOME)
            assertTrue("nome invisível '$invisivel' não pode gravar", clientesDoBanco().isEmpty())
            assertTrue(aberta)
        }
    }

    @Test
    fun `invisible name typed after error keeps informe o nome until visible text is entered`() {
        abrir(null)
        clicar(ClientesTextos.ADICIONAR_CLIENTE)
        mostra(ClientesTextos.INFORME_NOME)

        digitar(ClientesTextos.CAMPO_NOME, "\u200B")
        mostra(ClientesTextos.INFORME_NOME)

        digitar(ClientesTextos.CAMPO_NOME, "\u00A0")
        mostra(ClientesTextos.INFORME_NOME)

        digitar(ClientesTextos.CAMPO_NOME, "Ana Silva")
        naoMostra(ClientesTextos.INFORME_NOME)
        clicar(ClientesTextos.ADICIONAR_CLIENTE)
        esperar("gravou cliente com nome visível") { clientesDoBanco().any { it.name == "Ana Silva" } }
        esperar("a folha fechou") { !aberta }
    }

    @Test
    fun `editing only phone preserves legacy client with nbsp name`() {
        val legado = ClientEntity(
            id = "c-legado-nbsp",
            name = "\u00A0",
            phone = "",
            source = "whatsapp",
            nameConfirmed = true,
        )
        semear(listOf(legado))
        abrir(legado)
        digitar(ClientesTextos.CAMPO_TELEFONE, "(34) 99123-4567")
        clicar(ClientesTextos.SALVAR_CLIENTE)
        esperar("o telefone mudou") { clienteNoBanco(legado.id)?.phone == "(34) 99123-4567" }
        assertEquals("\u00A0", clienteNoBanco(legado.id)?.name)
        esperar("a folha fechou") { !aberta }
    }

    @Test
    fun `editing legacy client name to another invisible mark is rejected`() {
        val legado = ClientEntity(
            id = "c-legado-nbsp-edit",
            name = "\u00A0",
            phone = "(34) 99123-4567",
        )
        semear(listOf(legado))
        abrir(legado)
        digitar(ClientesTextos.CAMPO_NOME, "\u200B")
        clicar(ClientesTextos.SALVAR_CLIENTE)
        mostra(ClientesTextos.INFORME_NOME)
        assertEquals("\u00A0", clienteNoBanco(legado.id)?.name)
        assertTrue(aberta)
    }

    @Test
    fun `limitCatalogName preserves grapheme clusters without splitting combining marks zwj or flags`() {
        assertEquals("A".repeat(119), limitCatalogName("A".repeat(119) + "e\u0301"))
        assertEquals("A".repeat(117), limitCatalogName("A".repeat(117) + "\uD83D\uDC68\u200D\uD83D\uDC69"))
        assertEquals("A".repeat(118), limitCatalogName("A".repeat(118) + "\uD83C\uDDE7\uD83C\uDDF7"))
        assertEquals("João Silva", limitCatalogName("João Silva"))
        val exato120 = "A".repeat(120)
        assertEquals(exato120, limitCatalogName(exato120))
        assertEquals("Corte Navalhado VIP", limitCatalogName("Corte\r\nNavalhado\tVIP"))
    }
}
