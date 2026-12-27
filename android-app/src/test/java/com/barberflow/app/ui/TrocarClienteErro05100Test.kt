package com.barberflow.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.agenda.TrocarClienteStep
import com.barberflow.app.barbearia.clientPhoneErrorText
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.data.ClientEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Regressoes do lote 0.5.100-trocar-cliente-erro:
 * - TrocarClienteStep traz item de erro para o viewport e TalkBack ao falhar com lista rolada.
 * - clientPhoneErrorText nao pede DDD quando +55 ou 0055 ja tem DDD valido e excesso de digitos.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
class TrocarClienteErro05100Test : ClientesHarness() {

    private fun sampleClients(count: Int): List<ClientEntity> =
        (1..count).map { index ->
            val label = index.toString().padStart(2, '0')
            ClientEntity("c$label", "Cliente $label", "349910000$label")
        }

    private fun findVerticalLazyColumn(): SemanticsNode =
        allNodes().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollToIndex)
        } ?: error("nenhum LazyColumn vertical encontrado; textos: ${texts()}")

    private fun findLiveErrorNode(expectedText: String): SemanticsNode? =
        allNodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Assertive &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedText }
                }
        }

    @Test(timeout = 30_000)
    fun `TrocarClienteStep scrolls error into viewport when 25 clients scrolled to end`() {
        val clients = sampleClients(25)
        val expectedError = "Não foi possível trocar o cliente. O horário continua com Cliente 01."
        var errorMessage by mutableStateOf<String?>(null)

        mostrar(fontScale = 1.0f) {
            TrocarClienteStep(
                clients = clients,
                currentClientId = "c01",
                currentClientName = "Cliente 01",
                serviceName = "Corte",
                professionalName = "Rafael",
                searchQuery = "",
                errorMessage = errorMessage,
                enabled = true,
                onSearchChange = {},
                onSelectClient = {},
                onBack = {},
            )
        }

        val initialList = findVerticalLazyColumn()
        check(initialList.config[SemanticsActions.ScrollToIndex].action!!.invoke(clients.size + 4)) {
            "ScrollToIndex recusado"
        }
        repeat(4) { settle() }
        mostra("Cliente 25")

        errorMessage = expectedError
        repeat(4) { settle() }

        val updatedList = findVerticalLazyColumn()
        val listBounds = updatedList.boundsInRoot
        val errorNode = findLiveErrorNode(expectedError)
        assertNotNull("esperava '$expectedError' com LiveRegionMode.Assertive", errorNode)
        val errorBounds = errorNode!!.boundsInRoot
        assertTrue(
            "erro deve ficar visivel dentro da LazyColumn: error=$errorBounds list=$listBounds",
            errorBounds.height > 0f &&
                errorBounds.top >= listBounds.top - 1f &&
                errorBounds.bottom <= listBounds.bottom + 1f,
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h480dp-xhdpi")
    @Test(timeout = 30_000)
    fun `TrocarClienteStep brings error into view at w320dp 2_0x when scrolled down`() {
        val clients = sampleClients(25)
        val expectedError = "O cliente mudou este horário agora há pouco. Confira antes de alterar."
        var errorMessage by mutableStateOf<String?>(null)

        mostrar(fontScale = 2.0f) {
            TrocarClienteStep(
                clients = clients,
                currentClientId = "c01",
                currentClientName = "Cliente 01",
                serviceName = "Corte e barba",
                professionalName = "Rafael Silva",
                searchQuery = "",
                errorMessage = errorMessage,
                enabled = true,
                onSearchChange = {},
                onSelectClient = {},
                onBack = {},
            )
        }

        val initialList = findVerticalLazyColumn()
        check(initialList.config[SemanticsActions.ScrollToIndex].action!!.invoke(clients.size + 4)) {
            "ScrollToIndex recusado"
        }
        repeat(4) { settle() }
        mostra("Cliente 25")

        errorMessage = expectedError
        repeat(4) { settle() }

        val updatedList = findVerticalLazyColumn()
        val listBounds = updatedList.boundsInRoot
        val errorNode = findLiveErrorNode(expectedError)
        assertNotNull("esperava '$expectedError' com LiveRegionMode.Assertive em w320dp 2.0x", errorNode)
        val errorBounds = errorNode!!.boundsInRoot
        assertTrue(
            "erro deve ficar visivel em w320dp 2.0x: error=$errorBounds list=$listBounds",
            errorBounds.height > 0f &&
                errorBounds.top >= listBounds.top - 1f &&
                errorBounds.bottom <= listBounds.bottom + 1f,
        )
    }

    @Test(timeout = 30_000)
    fun `TrocarClienteStep keeps search field visible when error appears from top`() {
        val clients = sampleClients(12)
        val expectedError = "O cliente mudou este horário agora há pouco. Confira antes de alterar."
        var errorMessage by mutableStateOf<String?>(null)

        mostrar(fontScale = 1.0f) {
            TrocarClienteStep(
                clients = clients,
                currentClientId = "c01",
                currentClientName = "Cliente 01",
                serviceName = "Corte",
                professionalName = "Rafael",
                searchQuery = "",
                errorMessage = errorMessage,
                enabled = true,
                onSearchChange = {},
                onSelectClient = {},
                onBack = {},
            )
        }

        errorMessage = expectedError
        repeat(4) { settle() }

        assertNotNull("esperava '$expectedError' com LiveRegionMode.Assertive", findLiveErrorNode(expectedError))
        assertNotNull(
            "campo de busca deve continuar composto quando erro aparece no topo",
            nodeWithDescriptionOrNull("Buscar cliente por nome ou telefone"),
        )
    }

    @Test(timeout = 30_000)
    fun `clientPhoneErrorText asks DDD only when missing and rejects excess digits`() {
        assertFalse(isValidClientPhone("+55 99999-9999"))
        assertEquals(
            "Com +55, coloque o DDD: por exemplo +55 34 99999-9999.",
            clientPhoneErrorText("+55 99999-9999"),
        )

        assertFalse(isValidClientPhone("0055 99999-9999"))
        assertEquals(
            "Com 0055, coloque o DDD: por exemplo 0055 34 99999-9999.",
            clientPhoneErrorText("0055 99999-9999"),
        )

        assertFalse(isValidClientPhone("+55 34 99999-99999"))
        val plus55Excess = clientPhoneErrorText("+55 34 99999-99999")
        assertFalse("nao deve pedir DDD quando +55 ja tem DDD valido: $plus55Excess", plus55Excess.contains("coloque o DDD"))
        assertEquals("Com +55, há dígitos a mais: por exemplo +55 34 99999-9999.", plus55Excess)

        assertFalse(isValidClientPhone("+55 034 99999-99999"))
        assertFalse(clientPhoneErrorText("+55 034 99999-99999").contains("coloque o DDD"))

        assertFalse(isValidClientPhone("0055 34 99999-99999"))
        val doubleZeroExcess = clientPhoneErrorText("0055 34 99999-99999")
        assertFalse("nao deve pedir DDD quando 0055 ja tem DDD valido: $doubleZeroExcess", doubleZeroExcess.contains("coloque o DDD"))
        assertEquals("Com 0055, há dígitos a mais: por exemplo 0055 34 99999-9999.", doubleZeroExcess)

        assertFalse(isValidClientPhone("0055 034 99999-99999"))
        assertFalse(clientPhoneErrorText("0055 034 99999-99999").contains("coloque o DDD"))
    }
}
