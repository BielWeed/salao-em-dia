package com.barberflow.app.contatos

import androidx.compose.runtime.saveable.SaverScope
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Garante que as marcas da lista (até [TETO_CONTATOS] contatos) vivem no [ContatosFluxo] (ViewModel) e nunca são
 * serializadas no Bundle via [ContatosListaEstado.Saver].
 */
@RunWith(RobolectricTestRunner::class)
class ContatosListaEstadoSaverTest {
    private val store = ViewModelStore()
    private val fluxo = ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[ContatosFluxo::class.java]

    @After
    fun limpar() {
        store.clear()
    }

    @Test
    fun `saver does not serialize marks even with 5000 choices and marks survive via ContatosFluxo`() {
        val estado = ContatosListaEstado().apply {
            vincularFluxo(fluxo)
            filtro = FiltroContatos.ESCOLHIDOS
            busca = "mar"
            confirmarMarcar = true
            confirmarSair = true
            perguntarChave = "k-12"
            perguntarIndice = 1
            marcas = (1..TETO_CONTATOS).associate { i ->
                val tipo = if (i % 2 == 0) TipoEscolha.CLIENTE else TipoEscolha.BLOQUEAR
                "k-$i" to MarcaContato(tipo, if (tipo == TipoEscolha.CLIENTE) i % 2 else 0)
            }
        }

        val salvo = with(ContatosListaEstado.Saver) { SaverScope { true }.save(estado) }!!
        val itens = salvo as List<*>
        assertEquals(
            "o Bundle deve guardar só filtro, busca, dois booleanos, perguntarChave e perguntarIndice",
            listOf<Any>("ESCOLHIDOS", "mar", true, true, "k-12", 1),
            itens,
        )
        assertFalse(itens.any { it is Collection<*> })

        val restaurado = ContatosListaEstado.Saver.restore(salvo)!!
        assertTrue("nenhuma marca veio do Bundle", restaurado.marcas.isEmpty())

        restaurado.vincularFluxo(fluxo)
        assertEquals(FiltroContatos.ESCOLHIDOS, restaurado.filtro)
        assertEquals("mar", restaurado.busca)
        assertTrue(restaurado.confirmarMarcar)
        assertTrue(restaurado.confirmarSair)
        assertEquals("k-12", restaurado.perguntarChave)
        assertEquals(1, restaurado.perguntarIndice)
        assertEquals(TETO_CONTATOS, restaurado.marcas.size)
        assertEquals(MarcaContato(TipoEscolha.BLOQUEAR, 0), restaurado.marcas["k-1"])
        assertEquals(MarcaContato(TipoEscolha.CLIENTE, 0), restaurado.marcas["k-$TETO_CONTATOS"])
    }

    @Test
    fun `saver restore ignores legacy 6th entry with old serialized marks`() {
        val legado = listOf<Any>(
            "JA_CONVERSARAM",
            "ana",
            false,
            false,
            "",
            arrayListOf("k-velho", "CLIENTE", "0"),
        )
        val restaurado = ContatosListaEstado.Saver.restore(legado)!!
        assertEquals(FiltroContatos.JA_CONVERSARAM, restaurado.filtro)
        assertEquals("ana", restaurado.busca)
        assertTrue(restaurado.marcas.isEmpty())
    }

    @Test
    fun `fluxo clears marks on abrir, fechar and aoSairDaTela`() {
        fluxo.atualizarMarcas(mapOf("k-1" to MarcaContato(TipoEscolha.CLIENTE)))
        fluxo.abrir(ContatosCaminho.TRAZER, jaTemPermissao = true)
        assertTrue(fluxo.marcasDaLista.isEmpty())

        fluxo.atualizarMarcas(mapOf("k-2" to MarcaContato(TipoEscolha.BLOQUEAR)))
        fluxo.fechar()
        assertTrue(fluxo.marcasDaLista.isEmpty())

        fluxo.abrir(ContatosCaminho.BLOQUEAR, jaTemPermissao = true)
        fluxo.atualizarMarcas(mapOf("k-3" to MarcaContato(TipoEscolha.CLIENTE)))
        fluxo.aoSairDaTela()
        assertTrue(fluxo.marcasDaLista.isEmpty())
        assertEquals(EtapaContatos.FECHADO, fluxo.etapa)
    }

    @Test
    fun `standalone ContatosListaEstado keeps local marks without a linked ContatosFluxo`() {
        val estado = ContatosListaEstado()
        estado.marcar("k-1", MarcaContato(TipoEscolha.BLOQUEAR))
        assertEquals(mapOf("k-1" to MarcaContato(TipoEscolha.BLOQUEAR)), estado.marcas)

        estado.marcar("k-1", null)
        assertTrue(estado.marcas.isEmpty())
    }
}
