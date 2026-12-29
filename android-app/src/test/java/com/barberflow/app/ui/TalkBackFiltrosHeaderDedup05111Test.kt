package com.barberflow.app.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.clientesconversas.ClientesFiltros
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.FiltroClientes
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ScreenHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões de deduplicação TalkBack do lote 05111-talkback-filtros-header:
 * - ClientesFiltros (1,0x e 2,0x; com contagens e com 0/null): Role.Tab, Selected, ContentDescription,
 *   Text e children vazios na árvore mesclada e textos visíveis inteiros preservados em allUnmergedNodes().
 * - BarbeariaScreen.SectionHeader (1,0x e 2,0x; livre e host.busy = true): "Adicionar serviço" e
 *   "Adicionar profissional" com Role.Button, Text e children vazios, zero "+ Adicionar" em allNodes()
 *   e ambos os "+ Adicionar" visíveis inteiros em allUnmergedNodes().
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class TalkBackFiltrosHeaderDedup05111Test : ClientesSheetHarness() {
    private fun appDataPronto(): AppData = AppData(
        services = emptyList(),
        professionals = emptyList(),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        servicesLoaded = true,
        professionalsLoaded = true,
        workingHoursLoaded = true,
        professionalServicesLoaded = true,
    )

    private fun unmergedNodesInside(merged: SemanticsNode): List<SemanticsNode> =
        allUnmergedNodes().first { it.id == merged.id }
            .walk()
            .filter { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().isNotEmpty() }
            .toList()

    private fun assertFiltroDedup(
        onde: String,
        nome: String,
        numero: Int?,
        selecionado: Boolean,
    ): SemanticsNode {
        val desc = ClientesTextos.filtroDescricao(nome, numero)
        val node = nodeWithDescription(desc)
        assertEquals("$onde ($nome) deve expor Role.Tab", Role.Tab, node.role())
        assertEquals("$onde ($nome) deve expor Selected=$selecionado", selecionado, node.config.getOrNull(SemanticsProperties.Selected))
        assertEquals("$onde ($nome) deve expor contentDescription exato", listOf(desc), node.config.getOrNull(SemanticsProperties.ContentDescription))
        assertTrue("$onde ($nome) deve permanecer clicável", node.config.contains(SemanticsActions.OnClick))
        assertTrue(
            "$onde ($nome) não deve duplicar Text na árvore mesclada; veio=${node.config.getOrNull(SemanticsProperties.Text)}",
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue("$onde ($nome) não deve expor filhos na árvore mesclada", node.children.isEmpty())

        val textNodes = unmergedNodesInside(node)
        val unmergedTexts = textNodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
        val expectedTexts = if (numero != null) listOf(nome, numero.toString()) else listOf(nome)
        assertEquals("$onde ($nome) deve preservar textos visíveis em allUnmergedNodes()", expectedTexts, unmergedTexts)
        textNodes.forEach { textNode ->
            val rotulo = textNode.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString("") { it.text }
            confereInteiro(textNode, "$onde $nome/$rotulo")
        }
        return node
    }

    private fun assertFiltrosCenario(
        onde: String,
        escolhido: FiltroClientes,
        comVoce: Int?,
        bloqueados: Int?,
        fontScale: Float,
    ) {
        val cliques = mutableListOf<FiltroClientes>()
        mostrar(fontScale = fontScale) {
            ClientesFiltros(
                filtro = escolhido,
                comVoce = comVoce,
                bloqueados = bloqueados,
                onFiltro = { cliques += it },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        val numComVoce = comVoce?.takeIf { it > 0 }
        val numBloqueados = bloqueados?.takeIf { it > 0 }
        val todosNode = assertFiltroDedup(onde, ClientesTextos.FILTRO_TODOS, null, escolhido == FiltroClientes.TODOS)
        val comVoceNode = assertFiltroDedup(onde, ClientesTextos.FILTRO_COM_VOCE, numComVoce, escolhido == FiltroClientes.COM_VOCE)
        val bloqueadosNode = assertFiltroDedup(onde, ClientesTextos.FILTRO_BLOQUEADOS, numBloqueados, escolhido == FiltroClientes.BLOQUEADOS)

        val proibidos = buildSet {
            add(ClientesTextos.FILTRO_TODOS)
            add(ClientesTextos.FILTRO_COM_VOCE)
            add(ClientesTextos.FILTRO_BLOQUEADOS)
            add("0")
            if (numComVoce != null) add(numComVoce.toString())
            if (numBloqueados != null) add(numBloqueados.toString())
        }
        assertTrue(
            "$onde: nenhum nó mesclado deve duplicar rótulo ou contagem dos filtros; textos=${texts()}",
            allNodes().none { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text in proibidos }
            },
        )
        tocar(todosNode, ClientesTextos.FILTRO_TODOS)
        tocar(comVoceNode, ClientesTextos.FILTRO_COM_VOCE)
        tocar(bloqueadosNode, ClientesTextos.FILTRO_BLOQUEADOS)
        assertEquals(listOf(FiltroClientes.TODOS, FiltroClientes.COM_VOCE, FiltroClientes.BLOQUEADOS), cliques)
    }

    private fun assertSectionHeaderDedup(
        onde: String,
        esperarHabilitado: Boolean,
    ): Pair<SemanticsNode, SemanticsNode> {
        val addService = nodeWithDescription("Adicionar serviço")
        val addPro = nodeWithDescription("Adicionar profissional")
        for ((desc, node) in listOf("Adicionar serviço" to addService, "Adicionar profissional" to addPro)) {
            assertEquals("$onde ($desc) deve expor Role.Button", Role.Button, node.role())
            assertEquals("$onde ($desc) enabled", esperarHabilitado, node.isEnabled())
            assertEquals("$onde ($desc) deve expor contentDescription exato", listOf(desc), node.config.getOrNull(SemanticsProperties.ContentDescription))
            assertTrue(
                "$onde ($desc) não deve duplicar Text na árvore mesclada; veio=${node.config.getOrNull(SemanticsProperties.Text)}",
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            assertTrue("$onde ($desc) não deve expor filhos na árvore mesclada", node.children.isEmpty())

            val unmergedTextNodes = unmergedNodesInside(node)
            val unmergedTexts = unmergedTextNodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
            assertEquals("$onde ($desc) deve preservar '+ Adicionar' em allUnmergedNodes()", listOf("+ Adicionar"), unmergedTexts)
            confereInteiro(unmergedTextNodes.single(), "$onde $desc/+ Adicionar")
        }

        assertTrue(
            "$onde: '+ Adicionar' não pode aparecer em nenhum nó mesclado; textos=${texts()}",
            allNodes().none { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "+ Adicionar" }
            },
        )
        val unmergedAddCount = allUnmergedNodes().count { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "+ Adicionar"
        }
        assertEquals("$onde: ambos os '+ Adicionar' devem existir em allUnmergedNodes()", 2, unmergedAddCount)
        return addService to addPro
    }

    @Test(timeout = 30_000)
    fun `ClientesFiltros em 1_0x com contagens deduplica arvore mesclada e preserva unmerged`() {
        assertFiltrosCenario(
            onde = "ClientesFiltros 1.0x (6, 3)",
            escolhido = FiltroClientes.COM_VOCE,
            comVoce = 6,
            bloqueados = 3,
            fontScale = 1.0f,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun `ClientesFiltros em 2_0x com contagens deduplica arvore mesclada e preserva unmerged`() {
        assertFiltrosCenario(
            onde = "ClientesFiltros 2.0x (6, 3)",
            escolhido = FiltroClientes.BLOQUEADOS,
            comVoce = 6,
            bloqueados = 3,
            fontScale = 2.0f,
        )
    }

    @Test(timeout = 30_000)
    fun `ClientesFiltros em 1_0x com zero e null oculta numeros e deduplica arvore mesclada`() {
        assertFiltrosCenario(
            onde = "ClientesFiltros 1.0x (0, null)",
            escolhido = FiltroClientes.TODOS,
            comVoce = 0,
            bloqueados = null,
            fontScale = 1.0f,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun `ClientesFiltros em 2_0x com zero e null oculta numeros e deduplica arvore mesclada`() {
        assertFiltrosCenario(
            onde = "ClientesFiltros 2.0x (0, null)",
            escolhido = FiltroClientes.COM_VOCE,
            comVoce = 0,
            bloqueados = null,
            fontScale = 2.0f,
        )
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen SectionHeader em 1_0x deduplica + Adicionar e mantem acoes`() {
        mostrar(fontScale = 1.0f) {
            BarbeariaScreen(
                db = db,
                data = appDataPronto(),
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
            )
        }
        val (addService, _) = assertSectionHeaderDedup("SectionHeader 1.0x livre", esperarHabilitado = true)
        tocar(addService, "Adicionar serviço")
        mostra("Novo serviço")
        clicar("Cancelar")
        naoMostra("Novo serviço")
        tocar(nodeWithDescription("Adicionar profissional"), "Adicionar profissional")
        mostra("Novo profissional")
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun `BarbeariaScreen SectionHeader em 2_0x com busy true deduplica + Adicionar e mantem desabilitado`() {
        mostrar(fontScale = 2.0f) {
            BarbeariaScreen(
                db = db,
                data = appDataPronto(),
                host = ScreenHost(busy = true, execute = {}, navigate = {}, onOpenAppointment = {}),
            )
        }
        val (addService, addPro) = assertSectionHeaderDedup("SectionHeader 2.0x busy", esperarHabilitado = false)
        assertFalse(addService.isEnabled())
        assertFalse(addPro.isEnabled())
        addService.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        naoMostra("Novo serviço")
        addPro.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        naoMostra("Novo profissional")
    }
}
